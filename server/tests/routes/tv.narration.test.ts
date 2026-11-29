import express from 'express';
import { createServer, Server } from 'http';
import { AddressInfo } from 'net';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { createHash } from 'crypto';
import { config } from '../../src/config';
import { initDatabase, closeDatabase, execute } from '../../src/database';
import narration from '../../src/routes/narration';

describe('authorized book narration', () => {
  let temp: string, server: Server, base: string;
  const bytes = Buffer.from('ID3-recorded-book-audio-range-fixture');
  const digest = createHash('sha256').update(bytes).digest('hex');
  const original = config.storage.narration;
  beforeAll(async () => {
    temp=fs.mkdtempSync(path.join(os.tmpdir(),'readbook-narration-'));
    config.database.path=path.join(temp,'test.db');config.storage.narration=path.join(temp,'audio');
    await initDatabase();
    execute("INSERT INTO children(id,admin_id,name) VALUES(1,1,'QA')");
    execute("INSERT INTO devices(id,admin_id,child_id,device_token,last_online_at) VALUES(1,1,1,'audio-device',CURRENT_TIMESTAMP)");
    execute("INSERT INTO devices(id,admin_id,device_token,last_online_at) VALUES(2,1,'unbound-device',CURRENT_TIMESTAMP)");
    for (const id of [1,2,3]) execute("INSERT INTO books(id,admin_id,title,original_path,format,total_pages) VALUES(?,1,'Book','book.epub','epub',10)",[id]);
    execute('INSERT INTO book_assignments(book_id,child_id) VALUES(1,1),(3,1)');
    fs.mkdirSync(path.join(config.storage.narration,'1'),{recursive:true});
    fs.writeFileSync(path.join(config.storage.narration,'1',digest+'.mp3'),bytes);
    fs.writeFileSync(path.join(config.storage.narration,'1','manifest.json'),JSON.stringify({schemaVersion:1,bookId:1,audioSha256:digest,durationMs:5000,
      chapters:[{chapterIndex:1,sourceSha256:'1'.repeat(64),cues:[{wordIndex:0,startMs:1000,endMs:2000}]}],privatePath:'/private/audio'}));
    const app=express();app.use('/api/tv',narration);server=createServer(app);
    await new Promise<void>(resolve=>server.listen(0,'127.0.0.1',resolve));base=`http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  });
  afterAll(async()=>{await new Promise<void>(r=>{server.close(()=>r());server.closeAllConnections()});closeDatabase();config.storage.narration=original;fs.rmSync(temp,{recursive:true,force:true});});
  async function get(url: string, token='audio-device', extra: Record<string,string>={}) {
    return fetch(base+'/api/tv'+url,{headers:{Authorization:'Bearer '+token,...extra}});
  }
  it('returns a relative authorized asset URL without private data',async()=>{
    const r=await get('/books/1/narration');const body=await r.json() as any;
    expect(body.data.available).toBe(true);expect(body.data.audioUrl).toBe(`api/tv/books/1/narration/audio/${digest}`);
    expect(body.data.chapters[0].imageCues).toEqual([]);expect(JSON.stringify(body)).not.toContain('privatePath');
    expect(JSON.stringify(body)).not.toContain('audio-device');
  });
  it('serves exact byte ranges only for the assigned book',async()=>{
    const r=await get(`/books/1/narration/audio/${digest}`,'audio-device',{Range:'bytes=4-11'});
    expect(r.status).toBe(206);expect(r.headers.get('content-type')).toContain('audio/mpeg');
    expect(Buffer.from(await r.arrayBuffer())).toEqual(bytes.subarray(4,12));
    expect((await get(`/books/2/narration/audio/${digest}`)).status).not.toBe(200);
  });
  it('blocks invalid and unbound devices, other assets and malformed paths',async()=>{
    for (const token of ['invalid','unbound-device']) expect((await get('/books/1/narration',token)).ok).toBe(false);
    expect((await get(`/books/1/narration/audio/${'b'.repeat(64)}`)).status).toBe(404);
    expect((await get('/books/1/narration/audio/not-a-digest')).status).toBe(400);
  });
  it('reports no recording for a book absent from the supplied audio set',async()=>{
    expect((await (await get('/books/3/narration')).json() as any).data).toEqual({available:false});
  });
});
