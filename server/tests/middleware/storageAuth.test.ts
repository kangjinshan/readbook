import type { Request, Response } from 'express';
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
});
