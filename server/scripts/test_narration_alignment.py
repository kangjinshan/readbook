import unittest
from build_narration import SourceWords, align

def transcript(words):
    return {'phrases':[{'words':[{'text':w,'offsetMilliseconds':1000+i*500,'durationMilliseconds':400} for i,w in enumerate(words.split())]}]}

class NarrationAlignmentTests(unittest.TestCase):
    def test_joined_ocr_word_keeps_the_whole_spoken_phrase(self):
        html='<p>I am Nate the Great and mydog Sludge waits outside for me</p>'
        cues,_=align([{'index':1,'renderHtml':html}],transcript('I am Nate the Great and my dog Sludge waits outside for me'))
        cue=next(c for c in cues[0]['cues'] if c['wordIndex']==6)
        self.assertEqual((cue['startMs'],cue['endMs']),(4000,4900))

    def test_ocr_selects_the_letter_instead_of_the_neighboring_illustration(self):
        html='<p>I left a note for my mother</p><img src="letter.jpg"><img src="person.jpg"><p>I went to the house next door</p>'
        audio=transcript('I left a note for my mother Dear mother I will be back I went to the house next door')
        cues,_=align([{'index':1,'renderHtml':html}],audio,{'letter.jpg':'Dear mother I will be back','person.jpg':''})
        self.assertEqual(cues[0]['imageCues'],[{'imageIndex':0,'startMs':4500,'endMs':7400}])

    def test_drop_cap_spans_keep_javascript_word_ids(self):
        html='<p><span>M</span>y name is Nate the Great.</p>'
        parser=SourceWords(html)
        self.assertEqual(parser.canonical()[0]['text'],'my')
        self.assertEqual(parser.canonical()[0]['ids'],[0,1])
        cues,_=align([{'index':10,'renderHtml':html}],transcript('My name is Nate the Great'))
        self.assertEqual([c['wordIndex'] for c in cues[0]['cues']],list(range(7)))
        self.assertEqual(cues[0]['cues'][0]['startMs'],1000)
        self.assertEqual(cues[0]['cues'][1]['startMs'],1000)

    def test_hidden_magnification_does_not_shift_visible_page_timings(self):
        text='I am Nate the Great and I am a detective'
        html='<p>'+text+'</p><div class="mag3"><p>'+text+'</p></div><p>I like pancakes for my breakfast today</p>'
        parser=SourceWords(html)
        cues,_=align([{'index':1,'renderHtml':html}],transcript(text+' I like pancakes for my breakfast today'))
        self.assertEqual(len(parser.words),27)
        ids=[c['wordIndex'] for c in cues[0]['cues']]
        self.assertFalse(any(i in ids for i in range(10,20)))
        self.assertIn(20,ids)

    def test_handwritten_image_uses_only_the_intervening_recording(self):
        html='<p>I left a note for my mother</p><img src="letter.jpg"><p>I went to the house next door</p>'
        audio=transcript('I left a note for my mother Dear mother I will be back I went to the house next door')
        cues,_=align([{'index':1,'renderHtml':html}],audio)
        self.assertEqual(cues[0]['imageCues'],[{'imageIndex':0,'startMs':4500,'endMs':7400}])

    def test_unrelated_front_matter_does_not_receive_speech(self):
        chapters=[{'index':1,'renderHtml':'<p>Copyright publisher edition printed activities</p>'},
                  {'index':2,'renderHtml':'<p>I am Nate the Great and I work alone</p>'}]
        cues,_=align(chapters,transcript('I am Nate the Great and I work alone'))
        self.assertEqual([c['chapterIndex'] for c in cues],[2])

if __name__=='__main__':unittest.main()
