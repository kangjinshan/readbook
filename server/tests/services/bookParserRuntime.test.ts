import {
  extractContentBlocksFromEpubHtml,
  extractHeadingFromEpubHtml,
  extractStructuredTextFromEpubHtml,
  findFallbackEpubCoverHref,
  decodeEpubFont
} from '../../src/services/bookParserRuntime';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { execFileSync } from 'child_process';
const JSZip = require('jszip');

describe('bookParserRuntime epub text extraction', () => {
  it('decodes Adobe EPUB fonts while retaining bytes beyond the obfuscated header', () => {
    const plain = Buffer.alloc(1200, 42); plain.write('OTTO');
    const identifier = 'urn:uuid:12345678-1234-1234-1234-123456789abc';
    const encoded = decodeEpubFont(plain, 'http://ns.adobe.com/pdf/enc#RC', identifier);
    expect(encoded.subarray(1024)).toEqual(plain.subarray(1024));
    expect(encoded.subarray(0,4)).not.toEqual(plain.subarray(0,4));
    expect(decodeEpubFont(encoded, 'http://ns.adobe.com/pdf/enc#RC', identifier)).toEqual(plain);
    expect(plain.toString('ascii',0,4)).toBe('OTTO');
  });
  it('retains shared font URLs across chapters and extracts legacy font MIME types', async () => {
    const temp = fs.mkdtempSync(path.join(os.tmpdir(), 'reader-epub-font-'));
    try {
      const zip = new JSZip();
      zip.file('mimetype', 'application/epub+zip');
      zip.file('META-INF/container.xml', '<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="book.opf" media-type="application/oebps-package+xml"/></rootfiles></container>');
      zip.file('book.opf', '<package version="2.0"><metadata><dc:title xmlns:dc="http://purl.org/dc/elements/1.1/">Fixture</dc:title></metadata><manifest><item id="one" href="one.xhtml" media-type="application/xhtml+xml"/><item id="two" href="two.xhtml" media-type="application/xhtml+xml"/><item id="style" href="style.css" media-type="text/css"/><item id="font" href="fonts/book.ttf" media-type="application/x-font-ttf"/></manifest><spine><itemref idref="one"/><itemref idref="two"/></spine></package>');
      zip.file('style.css', '@font-face {font-family:Book;src:url(fonts/book.ttf)} body {font-family:Book}');
      zip.file('fonts/book.ttf', Buffer.from('fixture-font'));
      for (const name of ['one', 'two']) zip.file(name+'.xhtml', '<html><head><link href="style.css" rel="stylesheet" type="text/css"/></head><body class="publisher-body"><p>'+name+' story.</p></body></html>');
      const original = path.join(temp, 'book.epub');
      fs.writeFileSync(original, await zip.generateAsync({type:'nodebuffer'}));
      const parsed = path.join(temp, 'parsed');
      // Run the ESM EPUB dependency in a real Node process, outside Jest's VM.
      const result = JSON.parse(execFileSync(process.execPath, [
        '-r', 'ts-node/register/transpile-only', '-e',
        'require(process.argv[1]).parseBookDirect(JSON.parse(process.argv[2])).then(value=>process.stdout.write(JSON.stringify(value)))',
        path.resolve(__dirname, '../../src/services/bookParserRuntime.ts'),
        JSON.stringify({bookId:1,format:'epub',originalPath:original,parsedDir:parsed,parseMode:'webview'})
      ], {encoding:'utf8'}));
      expect(result.chapters).toHaveLength(2);
      expect(result.chapters[1].renderCssTexts).toEqual(result.chapters[0].renderCssTexts);
      expect(result.chapters[1].renderCssTexts?.[0]).toContain('url(assets/fonts_book.ttf)');
      expect(result.chapters[1].renderHtml).toContain('class="readbook-epub-body publisher-body"');
      expect(fs.readFileSync(path.join(parsed,'assets/fonts_book.ttf'),'utf8')).toBe('fixture-font');
    } finally { fs.rmSync(temp,{recursive:true,force:true}); }
  });
  it('preserves headings and paragraph boundaries from epub html', () => {
    const html = `
      <html>
        <body>
          <h1>三个学生</h1>
          <p>第一段第一句。</p>
          <p>第二段<br/>第二行。</p>
          <blockquote><p>引用段落。</p></blockquote>
          <section epub:type="footnotes"><aside epub:type="footnote"><p>脚注内容</p></aside></section>
        </body>
      </html>
    `;

    expect(extractHeadingFromEpubHtml(html)).toBe('三个学生');
    expect(extractStructuredTextFromEpubHtml(html)).toBe([
      '三个学生',
      '',
      '第一段第一句。',
      '',
      '第二段',
      '第二行。',
      '',
      '引用段落。',
    ].join('\n'));
  });

  it('falls back to manifest cover-image entries when getCoverImage is empty', () => {
    const href = findFallbackEpubCoverHref({
      metadata: {
        metas: {
          cover: 'cover.jpg',
        },
      },
      manifest: {
        'cover.jpg': {
          id: 'cover.jpg',
          href: 'EPUB/images/cover.jpg',
          mediaType: 'image/jpeg',
          properties: 'cover-image',
        },
      },
    });

    expect(href).toBe('EPUB/images/cover.jpg');
  });

  it('extracts text and image blocks from epub html', () => {
    const html = `
      <html>
        <body>
          <h2>第一章</h2>
          <p>开场白。</p>
          <p><img src="/tmp/parsed/12/assets/panel-1.jpg" alt="插图一" width="1200" height="1800" /></p>
          <div>
            <svg>
              <image width="815" height="1172" xlink:href="/tmp/parsed/12/assets/panel-2.jpg"></image>
            </svg>
          </div>
          <p>结尾。</p>
        </body>
      </html>
    `;

    expect(extractContentBlocksFromEpubHtml(html, '/tmp/parsed/12')).toEqual([
      { type: 'text', text: '第一章\n\n开场白。' },
      { type: 'image', assetPath: 'assets/panel-1.jpg', alt: '插图一', width: 1200, height: 1800 },
      { type: 'image', assetPath: 'assets/panel-2.jpg', width: 815, height: 1172 },
      { type: 'text', text: '结尾。' },
    ]);
  });
});
