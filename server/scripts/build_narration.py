"""Align an existing recording to EPUB source word IDs; never estimate by page ratio.

Inputs: chapter JSON directory, Azure Fast Transcription JSON, and the original MP3.
Outputs are private runtime assets and must not be committed.
"""
import argparse
import difflib
import hashlib
import json
import re
import shutil
from html.parser import HTMLParser
from pathlib import Path

WORD = re.compile(r"[A-Za-z]+(?:['’\-][A-Za-z]+)*")
BLOCKS = {'p','div','section','li','h1','h2','h3','h4','h5','h6','br','td','blockquote'}
VOID = {'img','br','hr','meta','link','input','source','area','wbr','embed','param','col','base'}

def norm(word):
    return re.sub('[^a-z]', '', word.lower())

class SourceWords(HTMLParser):
    def __init__(self, html):
        super().__init__(convert_charrefs=True)
        self.stack=[];self.words=[];self.images=[];self.stream_offset=0
        self.feed(html)

    def handle_starttag(self, tag, attrs):
        a=dict(attrs);classes=(a.get('class') or '').split();parent=self.stack[-1] if self.stack else ('',False,False)
        excluded=parent[1] or tag in {'script','style','svg','math'} or 'readbook-word' in classes
        hidden=parent[2] or any(re.fullmatch(r'mag\d*', c) for c in classes) or 'hidden' in a or 'display:none' in a.get('style','').replace(' ','')
        if tag in BLOCKS:self.stream_offset+=1
        if tag=='img' and not excluded:
            self.images.append({'index':len(self.images),'at':len(self.words),'src':a.get('src',''),'hidden':hidden or 'squeeze-amzn' in classes})
        if tag not in VOID:self.stack.append((tag,excluded,hidden))

    def handle_startendtag(self, tag, attrs):
        self.handle_starttag(tag,attrs)
        if tag not in VOID:self.handle_endtag(tag)

    def handle_endtag(self, tag):
        for i in range(len(self.stack)-1,-1,-1):
            if self.stack[i][0]==tag:self.stack=self.stack[:i];break
        if tag in BLOCKS:self.stream_offset+=1

    def handle_data(self, data):
        state=self.stack[-1] if self.stack else ('',False,False)
        if not state[1]:
            for m in WORD.finditer(data):
                if len(m[0])<=64:self.words.append({'index':len(self.words),'text':norm(m[0]),'start':self.stream_offset+m.start(),'end':self.stream_offset+m.end(),'hidden':state[2]})
        self.stream_offset+=len(data)

    def canonical(self):
        visible=[w for w in self.words if not w['hidden']]
        # Some fixed-layout editions bake the text into their background and
        # retain its transcript only in hidden magnification panels.
        words=visible if len(visible)>=10 or not self.words else self.words
        out=[]
        for w in words:
            if out and out[-1]['end']==w['start']:
                out[-1]['text']+=w['text'];out[-1]['ids'].append(w['index']);out[-1]['end']=w['end']
            else:out.append({'text':w['text'],'ids':[w['index']],'end':w['end']})
        return out

def align(chapters, transcript, image_texts=None, reviewed_images=None):
    spoken=[]
    for phrase in transcript['phrases']:
        for w in phrase.get('words',[]):
            tokens=WORD.findall(w['text'])
            for token in tokens:
                spoken.append({'text':norm(token),'start':int(w['offsetMilliseconds']),'end':int(w['offsetMilliseconds']+w['durationMilliseconds'])})
    source=[];parsers={}
    for chapter in chapters:
        parser=SourceWords(chapter.get('renderHtml') or '')
        parsers[chapter['index']]=parser
        for word in parser.canonical():source.append({**word,'chapter':chapter['index']})
    a=[w['text'] for w in spoken];b=[w['text'] for w in source]
    blocks=difflib.SequenceMatcher(None,a,b,autojunk=False).get_matching_blocks()
    matched={};audio_matched=set();end_indices={}
    for block in blocks:
        if block.size<5:continue
        for k in range(block.size):matched[block.b+k]=block.a+k;audio_matched.add(block.a+k)
    # Recover short recognition differences only between strong ordered anchors.
    anchors=sorted(matched)
    for left,right in zip(anchors,anchors[1:]):
        n=right-left-1;ai=matched[left]+1;aj=matched[right];m=aj-ai
        if 0<n<=10 and n==m:
            similarity=difflib.SequenceMatcher(None,' '.join(b[left+1:right]),' '.join(a[ai:aj])).ratio()
            if similarity>=.45:
                for k in range(n):matched[left+1+k]=ai+min(m-1,int(k*m/n));audio_matched.add(matched[left+1+k])
    # OCR-derived EPUBs sometimes join several printed words into one token.
    # Resolve these bounded gaps by characters between strong word anchors.
    anchors=sorted(matched)
    for left,right in zip(anchors,anchors[1:]):
        ai=matched[left]+1;aj=matched[right]
        if not (0<right-left-1<=80 and 0<aj-ai<=120):continue
        aa=''.join(a[ai:aj]);bb=''.join(b[left+1:right])
        match=difflib.SequenceMatcher(None,aa,bb,autojunk=False)
        if match.ratio()<.62:continue
        char_audio=[i for i in range(ai,aj) for _ in a[i]];char_map={}
        for block in match.get_matching_blocks():
            for k in range(block.size):char_map[block.b+k]=char_audio[block.a+k]
        offset=0
        for si in range(left+1,right):
            positions=[char_map[k] for k in range(offset,offset+len(b[si])) if k in char_map]
            if positions and len(positions)>=max(1,len(b[si])*.65):
                matched[si]=min(positions);end_indices[si]=max(positions)
                audio_matched.update(range(min(positions),max(positions)+1))
            offset+=len(b[si])
    cues={c['index']:[] for c in chapters};image_cues={c['index']:[] for c in chapters}
    for si,ai in sorted(matched.items()):
        word=source[si];audio=spoken[ai]
        for word_id in word['ids']:cues[word['chapter']].append({'wordIndex':word_id,'startMs':audio['start'],'endMs':spoken[end_indices.get(si,ai)]['end']})
    # Narrated handwriting/illustration text can occupy an unmatched audio gap.
    # Attach it only when exactly one illustrated asset lies between its anchors.
    matched_source=sorted(matched);image_gaps=[]
    for left,right in zip(matched_source,matched_source[1:]):
        if right!=left+1:continue
        p,q=source[left],source[right]
        ai=end_indices.get(left,matched[left])+1;aj=matched[right]
        if not (3<=aj-ai<=120) or spoken[aj]['start']-spoken[ai]['start']>90000:continue
        images=[]
        for chapter_id,parser in parsers.items():
            if not p['chapter']<=chapter_id<=q['chapter']:continue
            images.extend({**im,'chapter':chapter_id} for im in parser.images if not im['hidden'] and
                (chapter_id!=p['chapter'] or max(p['ids'])<im['at']) and (chapter_id!=q['chapter'] or im['at']<=min(q['ids'])))
        assets={im['src'] for im in images}
        if not assets:continue
        chosen=next(iter(assets)) if len(assets)==1 else None
        reviewed=(reviewed_images or {}).get(str(spoken[ai]['start']))
        if reviewed in assets:chosen=reviewed
        if not chosen and image_texts:
            scores=[]
            for asset in assets:
                ocr=[norm(w) for w in WORD.findall(image_texts.get(asset,''))]
                score=sum(block.size for block in difflib.SequenceMatcher(None,a[ai:aj],ocr,autojunk=False).get_matching_blocks())
                scores.append((score,asset))
            scores.sort(reverse=True)
            if scores[0][0]>=3 and scores[0][0]>scores[1][0]:chosen=scores[0][1]
        image_gaps.append({'startMs':spoken[ai]['start'],'endMs':spoken[aj-1]['end'],'text':' '.join(a[ai:aj]),'assets':sorted(assets),'chosen':chosen})
        if chosen:
            audio_matched.update(range(ai,aj))
            for im in images:
                if im['src']==chosen:image_cues[im['chapter']].append({'imageIndex':im['index'],'startMs':spoken[ai]['start'],'endMs':spoken[aj-1]['end']})
    result=[]
    for chapter in chapters:
        idx=chapter['index']
        if not cues[idx] and not image_cues[idx]:continue
        result.append({'chapterIndex':idx,'sourceSha256':hashlib.sha256(chapter['renderHtml'].encode()).hexdigest(),'cues':cues[idx],'imageCues':image_cues[idx]})
    report={'spokenWords':len(spoken),'matchedSpokenWords':len(audio_matched),'coverage':round(len(audio_matched)/max(1,len(spoken)),4),'chapters':len(result),'imageCues':sum(len(v) for v in image_cues.values()),'imageGaps':image_gaps}
    return result,report

def build(book_id, chapters_dir, transcript_file, audio_file, output_dir):
    chapters=sorted((json.loads(p.read_text()) for p in Path(chapters_dir).glob('chapter_*.json')),key=lambda c:c['index'])
    transcript=json.loads(Path(transcript_file).read_text())
    ocr_file=Path(chapters_dir)/'image-transcripts.json'
    reviewed_file=Path(chapters_dir)/'image-narration-overrides.json'
    timeline,report=align(chapters,transcript,json.loads(ocr_file.read_text()) if ocr_file.exists() else None,
        json.loads(reviewed_file.read_text()) if reviewed_file.exists() else None)
    audio=Path(audio_file)
    if audio.stat().st_size>64*1024*1024:raise ValueError('Recording exceeds the TV cache download limit')
    digest=hashlib.sha256(audio.read_bytes()).hexdigest()
    manifest={'schemaVersion':1,'bookId':book_id,'audioSha256':digest,'durationMs':int(transcript['durationMilliseconds']),'chapters':timeline}
    target=Path(output_dir)/str(book_id);target.mkdir(parents=True,exist_ok=True)
    (target/'manifest.json').write_text(json.dumps(manifest,separators=(',',':')))
    destination=target/(digest+'.mp3')
    if not destination.exists() or hashlib.sha256(destination.read_bytes()).hexdigest()!=digest:shutil.copyfile(audio,destination)
    (target/'alignment-report.json').write_text(json.dumps(report,indent=2))
    return report

if __name__=='__main__':
    p=argparse.ArgumentParser();p.add_argument('--book-id',type=int,required=True);p.add_argument('--chapters',required=True);p.add_argument('--transcript',required=True);p.add_argument('--audio',required=True);p.add_argument('--output',required=True);args=p.parse_args()
    print(json.dumps(build(args.book_id,args.chapters,args.transcript,args.audio,args.output)))
