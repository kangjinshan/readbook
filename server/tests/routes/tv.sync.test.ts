import express from 'express';
import * as fs from 'fs';
import * as os from 'os';
import * as path from 'path';
import { AddressInfo } from 'net';
import { closeDatabase, execute, initDatabase, queryOne } from '../../src/database';
import { config } from '../../src/config';

jest.mock('../../src/middleware/deviceAuth', () => ({
  deviceAuth: (req: express.Request, _res: express.Response, next: express.NextFunction) => {
    const request = req as express.Request & { adminId?: number; childId?: number; deviceId?: number };
    request.adminId = 1;
    request.childId = 1;
    request.deviceId = 1;
    next();
  },
  requireDeviceBound: (_req: express.Request, _res: express.Response, next: express.NextFunction) => next(),
}));

jest.mock('../../src/services/antiAddiction', () => ({
  antiAddictionService: {
    canStartReading: jest.fn(() => ({ allowed: true })),
    getTodayReadingMinutes: () => 0,
    getRollingWindowReadingMinutes: () => 0,
    getRollingWindowReadingSecondsForPolicy: () => 0,
    checkReadingStatus: () => ({ shouldLock: false }),
    getPolicy: () => ({
      dailyLimitMinutes: 120,
      continuousLimitMinutes: 45,
      restMinutes: 15,
      forbiddenStartTime: null,
      forbiddenEndTime: null,
      allowedFontSizes: ['medium'],
      allowedThemes: ['light'],
    }),
  },
}));

import tvRouter from '../../src/routes/tv';
import { antiAddictionService } from '../../src/services/antiAddiction';

async function createServer() {
  const app = express();
  app.use(express.json());
  app.use('/api/tv', tvRouter);

  return new Promise<{ server: import('http').Server; origin: string }>((resolve) => {
    const server = app.listen(0, '127.0.0.1', () => {
      const address = server.address() as AddressInfo;
      resolve({
        server,
        origin: `http://127.0.0.1:${address.port}`,
      });
    });
  });
}

async function closeServer(server: import('http').Server): Promise<void> {
  await new Promise<void>((resolve, reject) => {
    server.close((error) => {
      if (error) {
        reject(error);
        return;
      }
      resolve();
    });
    server.closeAllConnections?.();
  });
}

describe('tv shelf sync', () => {
  let tempDir: string;

  beforeEach(async () => {
    tempDir = fs.mkdtempSync(path.join(os.tmpdir(), 'readbook-tv-cover-'));
    config.database.path = path.join(tempDir, 'readbook.db');
    config.storage.originals = path.join(tempDir, 'storage', 'originals');
    config.storage.parsed = path.join(tempDir, 'storage', 'parsed');
    config.storage.covers = path.join(tempDir, 'storage', 'covers');
    fs.mkdirSync(config.storage.originals, { recursive: true });
    fs.mkdirSync(config.storage.parsed, { recursive: true });
    fs.mkdirSync(config.storage.covers, { recursive: true });

    await initDatabase();
    execute('INSERT INTO children (id, admin_id, name) VALUES (?, ?, ?)', [1, 1, '小明']);
    execute('INSERT INTO devices (id, admin_id, child_id, device_token) VALUES (?, ?, ?, ?)', [1, 1, 1, 'token-1']);
  });

  afterEach(() => {
    closeDatabase();
    fs.rmSync(tempDir, { recursive: true, force: true });
  });

  it('returns absolute cover urls for normalized stored cover paths', async () => {
    const bookResult = execute(
      `INSERT INTO books (admin_id, title, author, cover_path, original_path, format, total_pages, total_chapters, file_size)
       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)`,
      [1, 'TV Cover Book', 'Author', 'covers/7.png', '/tmp/book.epub', 'EPUB', 10, 1, 100]
    );
    execute('INSERT INTO book_assignments (book_id, child_id) VALUES (?, ?)', [bookResult.lastInsertRowId, 1]);

    const { server, origin } = await createServer();

    try {
      const response = await fetch(`${origin}/api/tv/sync`);
      const payload = await response.json() as {
        code: number;
        data: {
          books: Array<{ coverUrl: string | null }>;
        };
      };

      expect(response.status).toBe(200);
      expect(payload.code).toBe(0);
      expect(payload.data.books[0]?.coverUrl).toBe(`${origin}/storage/covers/7.png`);
    } finally {
      await closeServer(server);
    }
  });

  it('orders only this child\'s reads by instant, with stable ties and unread books last', async () => {
    for (const id of [5, 4, 3, 2, 1]) {
      execute("INSERT INTO books (id, admin_id, title, original_path, format, total_pages) VALUES (?, 1, ?, 'book.txt', 'TXT', 20)", [id, `Book ${id}`]);
      execute('INSERT INTO book_assignments (book_id, child_id) VALUES (?, 1)', [id]);
    }
    execute("INSERT INTO children (id, admin_id, name) VALUES (2, 1, 'Another child')");
    execute(`INSERT INTO reading_progress (child_id, book_id, current_page, last_read_at) VALUES
      (1, 2, 8, '2026-01-02T09:00:00+08:00'), (1, 4, 1, '2026-01-02 01:00:00'),
      (1, 5, 2, '2026-01-02 01:00:00.500'), (1, 3, 1, NULL), (2, 1, 9, '2026-02-01 10:00:00')`);

    const { server, origin } = await createServer();
    const sync = async () => {
      const { data } = await (await fetch(`${origin}/api/tv/sync`)).json() as {
        data: { books: Array<{ id: number; progress: { currentPage: number; lastReadAt: string | null; reset?: boolean } }> };
      };
      return data.books;
    };
    const post = async (route: string, body: Record<string, unknown>) => {
      const response = await fetch(`${origin}/api/tv/session/${route}`, {
        method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body),
      });
      return await response.json() as { code: number; data: { allowed?: boolean; sessionId?: string } };
    };
    try {
      const initial = await sync();
      expect(initial.map(b => b.id)).toEqual([5, 2, 4, 1, 3]);
      expect(initial[1].progress.lastReadAt).toBe('2026-01-02T01:00:00.000Z');
      expect(initial[3].progress).toEqual({ currentPage: 1, lastReadAt: null });
      expect(initial[4].progress).toEqual({ currentPage: 1, lastReadAt: null, reset: true });

      jest.mocked(antiAddictionService.canStartReading).mockReturnValueOnce({ allowed: false });
      expect((await post('start', { bookId: 1, startPage: 1 })).data.allowed).toBe(false);
      expect(await sync()).toEqual(initial);

      // Reopening promotes the book before a heartbeat, without moving its saved page.
      const session = await post('start', { bookId: 2, startPage: 1 });
      expect(session.data.allowed).toBe(true);
      const reopened = await sync();
      expect(reopened.map(b => b.id)).toEqual([2, 5, 4, 1, 3]);
      expect(reopened[0].progress.currentPage).toBe(8);
      expect((await post('heartbeat', { sessionId: session.data.sessionId, currentPage: 9, durationSeconds: 0 })).code).toBe(0);
      expect((await sync())[0].progress.currentPage).toBe(9);
      expect(queryOne('SELECT total_time_seconds FROM reading_progress WHERE child_id = 1 AND book_id = 2')).toEqual({ total_time_seconds: 0 });
    } finally {
      await closeServer(server);
    }
  });
});
