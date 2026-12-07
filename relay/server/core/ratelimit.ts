// Relay-side supervision of the senders' own pacing (PROTOCOL §6.2): one direction of one session
// may not forward more than 1.5x its token-bucket allowance in any 10 second window.

import { LIMITS } from "./codes.ts";

export function allowanceBytes(pace: { kbps: number; burstKb: number }): number {
  return Math.round(LIMITS.rateSlack * ((pace.kbps * 10 / 8) * 1000 + pace.burstKb * 1024));
}

/**
 * 10 one-second buckets of bytes and frames. The window totals are kept as running sums that are
 * recomputed only when the second changes, so the per-frame cost is O(1).
 */
export class RateWindow {
  private secs = new Float64Array(LIMITS.rateWindowS).fill(-1);
  private bytes = new Float64Array(LIMITS.rateWindowS);
  private frames = new Int32Array(LIMITS.rateWindowS);
  private lastSec = Number.NaN;
  private totalBytes = 0;
  private totalFrames = 0;

  /** Brings the running totals up to date for `nowMs` and returns its second. */
  private sync(nowMs: number): number {
    const sec = Math.floor(nowMs / 1000);
    if (sec !== this.lastSec) {
      const min = sec - LIMITS.rateWindowS;
      let b = 0;
      let f = 0;
      for (let i = 0; i < this.secs.length; i++) {
        if (this.secs[i]! > min) {
          b += this.bytes[i]!;
          f += this.frames[i]!;
        }
      }
      this.totalBytes = b;
      this.totalFrames = f;
      this.lastSec = sec;
    }
    return sec;
  }

  total(nowMs: number): number {
    this.sync(nowMs);
    return this.totalBytes;
  }

  frameCount(nowMs: number): number {
    this.sync(nowMs);
    return this.totalFrames;
  }

  /** Record one frame of `n` bytes. */
  add(nowMs: number, n: number): void {
    const sec = this.sync(nowMs);
    const i = ((sec % LIMITS.rateWindowS) + LIMITS.rateWindowS) % LIMITS.rateWindowS;
    if (this.secs[i] !== sec) {
      // A bucket still counted in the totals (only possible after the clock went backwards) is replaced.
      if (this.secs[i]! > sec - LIMITS.rateWindowS) {
        this.totalBytes -= this.bytes[i]!;
        this.totalFrames -= this.frames[i]!;
      }
      this.secs[i] = sec;
      this.bytes[i] = 0;
      this.frames[i] = 0;
    }
    this.bytes[i]! += n;
    this.frames[i]! += 1;
    this.totalBytes += n;
    this.totalFrames += 1;
  }

  /**
   * Would one more frame of `n` bytes now exceed `limit` bytes, or `maxFrames` frames, in the window?
   * A limit of 0 never trips.
   */
  wouldExceed(nowMs: number, n: number, limit: number, maxFrames = 0): boolean {
    this.sync(nowMs);
    if (limit > 0 && this.totalBytes + n > limit) return true;
    return maxFrames > 0 && this.totalFrames + 1 > maxFrames;
  }
}
