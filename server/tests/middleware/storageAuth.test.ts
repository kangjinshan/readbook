import express, { type Request, type Response } from 'express';
import { createServer } from 'http';
import { AddressInfo } from 'net';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { applyStorageStaticHeaders } from '../../src/app';
import { storageAuth } from '../../src/middleware/storageAuth';

function createResponseMock() {
  const response = {
    status: jest.fn().mockReturnThis(),
    json: jest.fn().mockReturnThis(),
  };
  return response as unknown as Response;
}

describe('storageAuth', () => {
  it.each(['/narration/1/audio.mp3','//narration/1/audio.mp3','/%6e%61rration/1/audio.mp3','/other/../narration/1/audio.mp3'])('does not let static path %s bypass narration authorization', path => {
    const req = {path,session:{adminId:1},headers:{authorization:'Bearer anything'}} as unknown as Request;
    const res=createResponseMock(); const next=jest.fn();
    storageAuth(req,res,next);
    expect(next).not.toHaveBeenCalled();
    expect((res as any).json).toHaveBeenCalledWith(expect.objectContaining({code:3005}));
  });
  it('allows public access to cover resources without authentication', () => {
    const req = {
      path: '/covers/52.jpeg',
      session: undefined,
      headers: {},
    } as unknown as Request;
    const res = createResponseMock();
    const next = jest.fn();

    storageAuth(req, res, next);

    expect(next).toHaveBeenCalledTimes(1);
    expect((res as any).status).not.toHaveBeenCalled();
  });

  it('sets private long-lived cache headers only for parsed EPUB assets', async () => {
    const tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'readbook-storage-cache-'));
    const assetDir = path.join(tempDir, 'parsed', '74', 'assets');
    const coverDir = path.join(tempDir, 'covers');
    fs.mkdirSync(assetDir, { recursive: true });
    fs.mkdirSync(coverDir, { recursive: true });
    fs.writeFileSync(path.join(assetDir, 'pic.jpg'), Buffer.from('jpg-bytes'));
    fs.writeFileSync(path.join(tempDir, 'parsed', '74', 'chapter_1.json'), '{}');
    fs.writeFileSync(path.join(coverDir, '74.jpg'), Buffer.from('cover-bytes'));

    const app = express();
    app.use('/storage', express.static(tempDir, {
      setHeaders: (res, filePath) => applyStorageStaticHeaders(res, filePath, tempDir),
    }));
    const server = createServer(app);
    await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
    const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
    try {
      const assetRes = await fetch(`${base}/storage/parsed/74/assets/pic.jpg`);
      expect(assetRes.status).toBe(200);
      expect(assetRes.headers.get('cache-control')).toBe('private, max-age=604800');
      expect(assetRes.headers.get('vary')).toBe('Authorization');

      const chapterJsonRes = await fetch(`${base}/storage/parsed/74/chapter_1.json`);
      expect(chapterJsonRes.status).toBe(200);
      expect(chapterJsonRes.headers.get('cache-control')).toBe('public, max-age=0');

      const coverRes = await fetch(`${base}/storage/covers/74.jpg`);
      expect(coverRes.status).toBe(200);
      expect(coverRes.headers.get('cache-control')).toBe('public, max-age=0');
    } finally {
      await new Promise<void>((resolve) => { server.close(() => resolve()); server.closeAllConnections(); });
      fs.rmSync(tempDir, { recursive: true, force: true });
    }
  });
});
