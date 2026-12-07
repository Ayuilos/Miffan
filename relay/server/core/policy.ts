// Admission checks for new sessions, in the order of PROTOCOL §6.4 (the access-code and
// channel-validity checks happen earlier, while routing).

import type { BudgetState } from "./budget.ts";
import { HTTP_STATUS, meterChannel, type Channel, type Reason } from "./codes.ts";
import type { Policy } from "./config.ts";
import { quotaStatus, type Counted } from "./ledger.ts";
import { nextUtcMidnight, secondsUntil } from "./time.ts";

export interface Rejection {
  status: number;
  reason: Reason;
  retryAfter?: number;
}

export interface SessionRequest {
  ch: Channel;
  hostOnline: boolean;
  policy: Policy;
  budget: BudgetState;
  counted: Counted;
  /** Sessions currently open on the host, paired or not. */
  sessions: number;
  now: number;
  /** True when the relay supports `media-dgram` (`capabilities.dgram === "udp"`). */
  dgramEnabled?: boolean;
  /** True when the online connector declared `dgram: true` in `auth`. */
  hostDgram?: boolean;
  /** True when the online connector declared `p2p: true` in `auth`. */
  hostP2p?: boolean;
  /** True when the online connector declared `p2pDgram: true` in `auth` (P2P-only `media-dgram` without relay UDP). */
  hostP2pDgram?: boolean;
}

function reject(reason: Reason, retryAfter?: number): Rejection {
  return { status: HTTP_STATUS[reason] ?? 400, reason, ...(retryAfter !== undefined ? { retryAfter } : {}) };
}

export function checkNewSession(r: SessionRequest): Rejection | null {
  if (!r.hostOnline) return reject("host_offline", 30);
  const p2pOnlyDgram = r.ch === "media-dgram" && !r.dgramEnabled && Boolean(r.hostP2pDgram);
  const mch = p2pOnlyDgram ? "control" : meterChannel(r.ch);
  if (r.ch === "media-dgram") {
    if (r.dgramEnabled) {
      if (!r.hostDgram) return reject("dgram_unsupported");
    } else if (!r.hostP2pDgram) {
      return reject("dgram_disabled");
    }
  }
  if (r.ch === "p2p" && !r.hostP2p) return reject("p2p_unsupported");
  if (mch === "media" && !r.policy.media.allowed) return reject("media_disabled");
  if (r.budget === "closed") return reject("relay_busy", secondsUntil(nextUtcMidnight(r.now), r.now));
  if (mch === "media" && r.budget === "media_paused") return reject("relay_busy", secondsUntil(nextUtcMidnight(r.now), r.now));
  const q = quotaStatus(r.policy, r.counted, mch, r.now);
  if (q.exhausted) return reject("quota_exhausted", secondsUntil(q.resetAt, r.now));
  const max = r.policy.limits.sessionsPerHost;
  if (max > 0 && r.sessions >= max) return reject("too_many_sessions");
  return null;
}

/**
 * Why a running media session must be closed, if it must (PROTOCOL §6.4, last paragraph).
 * Control sessions are never cut short by quota or budget.
 */
export function mediaSessionVerdict(
  policy: Policy,
  budget: BudgetState,
  c: Counted,
  now: number,
): { code: "relay_busy" | "quota_exhausted" } | null {
  if (budget === "closed" || budget === "media_paused") return { code: "relay_busy" };
  if (quotaStatus(policy, c, "media", now).exhausted) return { code: "quota_exhausted" };
  return null;
}
