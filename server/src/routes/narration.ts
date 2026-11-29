import { Router } from 'express';
import { promises as fs } from 'fs';
import * as path from 'path';
import { config, ErrorCodes } from '../config';
import { queryOne } from '../database';
import { deviceAuth, requireDeviceBound } from '../middleware/deviceAuth';
import { asyncHandler } from '../middleware/errorHandler';
import { error, success } from '../utils/response';
import { parseRouteInt } from '../utils/validator';

const router = Router();
router.use('/books/:bookId/narration', deviceAuth, requireDeviceBound, (req, res, next) => {
  const bookId = parseRouteInt(req.params.bookId);
  if (bookId === null) { error(res, ErrorCodes.PARAM_ERROR); return; }
  const book = queryOne(`SELECT b.id FROM books b JOIN book_assignments ba ON ba.book_id=b.id
    WHERE b.id=? AND b.admin_id=? AND ba.child_id=?`, [bookId, req.adminId, req.childId]);
  if (!book) { error(res, ErrorCodes.BOOK_ACCESS_DENIED); return; }
  next();
});

async function manifest(bookId: number) {
  try {
    const raw = JSON.parse(await fs.readFile(path.resolve(config.storage.narration, String(bookId), 'manifest.json'), 'utf8'));
    if (raw.schemaVersion !== 1 || raw.bookId !== bookId || !/^[a-f0-9]{64}$/.test(raw.audioSha256) ||
        !Number.isSafeInteger(raw.durationMs) || raw.durationMs <= 0 || !Array.isArray(raw.chapters)) return null;
    const validTime = (cue: any) => cue && Number.isSafeInteger(cue.startMs) && Number.isSafeInteger(cue.endMs) &&
      cue.startMs >= 0 && cue.endMs > cue.startMs && cue.endMs <= raw.durationMs;
    if (!raw.chapters.every((c: any) => c && Number.isSafeInteger(c.chapterIndex) && c.chapterIndex >= 0 &&
      /^[a-f0-9]{64}$/.test(c.sourceSha256) && Array.isArray(c.cues) &&
      c.cues.every((cue: any) => validTime(cue) && Number.isSafeInteger(cue.wordIndex) && cue.wordIndex >= 0) &&
      Array.isArray(c.imageCues ?? []) && (c.imageCues ?? []).every((cue: any) => validTime(cue) && Number.isSafeInteger(cue.imageIndex) && cue.imageIndex >= 0))) return null;
    return raw;
  } catch { return null; }
}

router.get('/books/:bookId/narration', asyncHandler(async (req, res) => {
  res.setHeader('Cache-Control', 'private, no-cache');
  const bookId = Number(req.params.bookId);
  const data = await manifest(bookId);
  if (!data) { success(res, { available: false }); return; }
  // The asset URL is relative and remains on the authenticated TV API origin.
  success(res, { available: true, schemaVersion: 1, bookId,
    audioUrl: `api/tv/books/${bookId}/narration/audio/${data.audioSha256}`,
    audioSha256: data.audioSha256, durationMs: data.durationMs,
    chapters: data.chapters.map((c: any) => ({chapterIndex: c.chapterIndex, sourceSha256: c.sourceSha256,
      cues: c.cues, imageCues: c.imageCues || []})) });
}));

router.get('/books/:bookId/narration/audio/:digest', asyncHandler(async (req, res) => {
  const bookId = Number(req.params.bookId), digest = req.params.digest;
  if (!/^[a-f0-9]{64}$/.test(digest)) { error(res, ErrorCodes.PARAM_ERROR); return; }
  const data = await manifest(bookId);
  if (!data || digest !== data.audioSha256) { error(res, ErrorCodes.BOOK_NOT_FOUND); return; }
  const file = path.resolve(config.storage.narration, String(bookId), digest + '.mp3');
  try { await fs.access(file); } catch { error(res, ErrorCodes.BOOK_NOT_FOUND); return; }
  res.setHeader('Cache-Control', 'private, max-age=86400');
  res.type('audio/mpeg');
  // Express handles authenticated byte ranges used by the TV player's seeks.
  res.sendFile(file);
}));

export default router;
