/**
 * What the server keeps in D1 (tables in schema.sql). All amounts are "plan seconds": a second of
 * audio on a model costing $0.10 an hour, so a pricier model uses them up faster (see weighted).
 */

/** One model Isaac picked on his model page (yiddishvoicetotext.com, Models), with its price. */
export interface ModelChoice { id: string; per_hour: number | null }
/** Main model first, then the backups, for people without and with the subscription. */
export interface Models { free: ModelChoice[]; paid: ModelChoice[] }

/** Used until Isaac saves a choice: the app's model and its backup before 2026-11-20. */
export const DEFAULT_MODELS: Models = {
  free: [{ id: "microsoft/mai-transcribe-2", per_hour: 0.1 }, { id: "openai/gpt-transcribe", per_hour: 0.27 }],
  paid: [{ id: "microsoft/mai-transcribe-2", per_hour: 0.1 }, { id: "openai/gpt-transcribe", per_hour: 0.27 }],
};

/**
 * A Google Play subscription linked to the phone. [expiry] is the end of the paid month, in ms.
 * [state] is what Google said the last time this server asked (ACTIVE, IN_GRACE_PERIOD, ON_HOLD,
 * CANCELED, EXPIRED, ..., or GONE when Google no longer knows the token), [checked] when it asked
 * (ms). Both are null for rows saved before 2026-11-25. [period] is the paid month its hours count in
 * (see usagePeriod); null means [expiry].
 */
export interface Sub { token: string; product: string; expiry: number; state?: string | null; checked?: number | null;
                       period?: number | null }

/**
 * The paid month [next] counts its hours in, after [prev] (the same subscription as stored, or null):
 * its expiry, so each paid renewal starts 10 fresh hours, except in Google's grace period. There
 * Google moves the expiry forward while the renewal is still unpaid, so the hours keep counting in
 * the month before (Isaac, 2026-11-25). The d1Store's saveSubscription applies the same rule in SQL.
 */
export function usagePeriod(prev: Sub | null | undefined, next: Sub): number {
  return next.state === "IN_GRACE_PERIOD" && prev ? prev.period ?? prev.expiry : next.expiry;
}

/**
 * Hours Isaac gave a person on his Access page, shared by every phone with its access code, or given to
 * one phone on his Failed checks page ([device] set, no code needed). [seconds] is plan seconds a month,
 * null for unlimited; [used] is this month's.
 */
export interface Grant { id: number; who: string; seconds: number | null; used: number; device: string | null }

/** What the app says about a phone whose check failed (POST /v1/register). */
export interface FailedCheck { model: string; android: string; app_version: string; reason: string }

export interface Account {
  freeUsed: number;
  /** The grant for the access code the call carried, else one given to this phone, or null. */
  grant: Grant | null;
  models: Models;
  /** The phone's latest subscription (maybe expired), with the plan seconds used this paid month. */
  sub: (Sub & { used: number }) | null;
  /** Extra hours bought, in plan seconds. Usable only while subscribed. */
  credit: number;
}

export type Bucket = "grant" | "free" | "sub" | "credit";

/**
 * A recording's hold while it is at OpenRouter (table recording_holds): [seconds] held on [bucket] for [device] in [month],
 * on [sub] or [grant] when it is theirs, made at [at] (ms). [id] is random. [recording] is the phone's own name for the
 * recording (X-Recording-Id), so the same recording sent again holds and counts once; null for requests without one.
 */
export interface Hold { id: string; device: string; month: string; bucket: Bucket; seconds: number; sub: Sub | null;
                        grant: Grant | null; at: number; recording?: string | null }

/**
 * How a recording's hold stands after [Store.claim]: "held" (this call holds it), "reused" (the same recording already
 * holds it, or settled with nothing: settle with [hold], which is where it really is, and [charged] says what it already
 * counted, null while it is still held), or "settled" (the same recording was already counted [seconds] of audio: send
 * it, count nothing).
 */
export type Claim =
  | { kind: "held"; hold: Hold }
  | { kind: "reused"; hold: Hold; charged: number | null }
  | { kind: "settled"; seconds: number };

/** When holds made before then (ms) whose work never ended are given back (Store.account): Yiddish takes and recordings. */
export interface StaleBefore { takes: number; recordings: number }

/** D1's error for a table that isn't there yet (a table added by hand before a deploy, schema.sql). */
export const noTable = (e: unknown) => /no such table/i.test(String((e as Error | null)?.message ?? e));
/** D1's error for a column added by hand and not yet there (schema.sql, recording_holds). */
export const noColumn = (e: unknown) => /no such column/i.test(String((e as Error | null)?.message ?? e));

/**
 * How long a settled recording's row is kept (ms), so the same recording sent again counts once (review 2026-12-07): the
 * app waits 70 s for an answer and Cloudflare gives the work 30 s after the phone hangs up (RECORDING_RUNS_MS in
 * index.ts), then the whole file sent again gets its own 70 s. Three of those runs leaves room for both uploads.
 */
export const RECORDING_REUSE_MS = 3 * 100_000;

export interface Store {
  /**
   * [code] is the access code the call carried (normalized, see accessCode), or null. With [stale], first gives back,
   * once, the phone's Yiddish holds and recording holds made before its times whose work never ended (state expired).
   */
  account(device: string, month: string, code?: string | null, stale?: StaleBefore | null): Promise<Account>;
  /**
   * Holds [hold]'s seconds on its bucket for a recording about to be sent, only while what it used is still under [limit]
   * (null: no limit; bought hours: while any are left), in one statement, so calls at the same moment can't all pass on
   * the same last second, and writes the hold's row in the same transaction. With [hold].recording (the phone's own name
   * for the recording), the same recording sent again (its upload while recording dropped, then the whole file) finds
   * that row instead: "reused" while it is held, "settled" once it was counted, so it never holds or counts twice.
   * settle then counts it, or account gives it back once it is older than any request can run.
   */
  claim(hold: Hold, limit: number | null): Promise<Claim | null>;
  /**
   * The row of [device]'s recording named [recording] (held or settled), or null. A retry of a recording this server
   * already holds or counted goes through even when nothing is left now: that recording's time was taken already.
   */
  claimed(device: string, recording: string): Promise<Claim | null>;
  /**
   * Counts [hold] [seconds] (what OpenRouter measured, 0 when no model typed it) in place of what it held, once; a hold
   * given back since (expired) is counted all of [seconds]. A row the phone named stays [RECORDING_REUSE_MS] for the same
   * recording sent again, and is then deleted with the others; bought hours can stay below zero, as in charge.
   */
  settle(hold: Hold, seconds: number): Promise<void>;
  /**
   * Adds [seconds] to what [bucket] used; a negative amount gives back part of what reserve held. Bought hours can
   * stay below zero after a recording started on their last seconds ran over; a top-up counts from zero (addTopup).
   */
  charge(device: string, month: string, bucket: Bucket, seconds: number, sub: Sub | null, grant?: Grant | null): Promise<void>;
  saveSubscription(device: string, sub: Sub): Promise<void>;
  /**
   * Adds a bought top-up once, onto zero when the bought hours are below it, so going over on the last seconds is
   * never a debt against it. False when this purchase was already counted.
   */
  addTopup(token: string, device: string, seconds: number, now: number): Promise<boolean>;
  /**
   * When Google was last asked whether this phone's counted top-ups were refunded (the oldest of them;
   * one never asked about counts from when it was bought), or null when it has none.
   */
  topupsChecked(device: string): Promise<number | null>;
  /** The purchase tokens of [device]'s counted top-ups last checked (or bought, if never checked) before [before]. */
  staleTopups(device: string, before: number): Promise<string[]>;
  /**
   * Takes back what is left of each voided top-up's own hours from its phone (the oldest bought hours used first),
   * never below zero, once per top-up. Then marks as checked at [now] the counted top-ups Google's refund list covered
   * (last checked, or bought, since [since]) and all of [device]'s, which were asked about one by one. Answers how many
   * were taken back.
   */
  takeBackTopups(voided: string[], now: number, since: number, device: string): Promise<number>;
  /**
   * Holds [seconds] on [bucket] for the Yiddish take [take] before it is sent, only if all of them fit under [limit]
   * (null: no limit; bought hours: while that many are left), in one batch with the take's row (table yiddish_takes),
   * so takes at the same moment can't share the last seconds. False when they don't fit.
   */
  holdTake(take: string, device: string, month: string, bucket: Bucket, seconds: number, limit: number | null,
           sub: Sub | null, grant: Grant | null, now: number): Promise<boolean>;
  /**
   * Counts the held take [take] [seconds] in place of its hold, once, with [job] when it is a shared file's job; a take
   * whose hold expired is counted all of [seconds]. Bought hours a take runs over stay below zero until the next top-up.
   * False when it wasn't held or was already counted or given back.
   */
  settleTake(take: string, seconds: number, job: string | null): Promise<boolean>;
  /** Gives back what the take [take] holds, once, when it wasn't typed. */
  releaseTake(take: string): Promise<boolean>;
  /** Gives back what the shared file whose job is [job] was counted, once, when that job failed after it started. */
  refundJob(job: string): Promise<boolean>;
  /** Saves a failed check on the Failed checks list, counting each report. */
  failedCheck(device: string, report: FailedCheck, now: number): Promise<void>;
  /** The phone passed: it leaves the list, unless Isaac gave it hours. */
  passedCheck(device: string): Promise<void>;
}

function parseModels(json: string | undefined, fallback: ModelChoice[]): ModelChoice[] {
  try {
    const list = JSON.parse(json ?? "") as ModelChoice[];
    if (Array.isArray(list) && list.length && list.every((m) => typeof m.id === "string")) return list;
  } catch { /* use the default */ }
  return fallback;
}

/** Which counter a hold is on: the columns yiddish_takes and recording_holds share (schema.sql). */
interface HeldOn { device: string; month: string; bucket: Bucket; grant_id: number | null; sub_token: string | null;
                   sub_period: number | null }

/** A row of yiddish_takes (schema.sql). */
interface TakeRow extends HeldOn { take: string; held: number; charged: number | null; state: string; job: string | null }

/** A row of recording_holds (schema.sql). */
interface HoldRow extends HeldOn { id: string; held: number; charged: number | null; state: string; created_at: number;
                                   recording: string | null }

/** The two tables of holds: Yiddish takes by their Worker's id, recordings by their own. */
type Holds = { table: "yiddish_takes"; key: "take" } | { table: "recording_holds"; key: "id" };
const TAKES: Holds = { table: "yiddish_takes", key: "take" };
const RECORDINGS: Holds = { table: "recording_holds", key: "id" };

export function d1Store(db: D1Database): Store {
  /**
   * Adds [seconds] to the counter row of [table] keyed by [keys]; a negative amount (giving back what reserve
   * held) only changes a row that is there. [table] and [keys] are this file's own names, never input.
   */
  const add = (table: string, keys: [string, string], values: [string | number, string | number], seconds: number) =>
    (seconds < 0
      ? db.prepare(`UPDATE ${table} SET seconds = seconds + ? WHERE ${keys[0]} = ? AND ${keys[1]} = ?`).bind(seconds, ...values)
      : db.prepare(`INSERT INTO ${table} (${keys[0]}, ${keys[1]}, seconds) VALUES (?, ?, ?) ON CONFLICT (${keys[0]}, ${keys[1]}) ` +
          "DO UPDATE SET seconds = seconds + excluded.seconds").bind(...values, seconds)).run();
  /**
   * For a batch: adds [amount] (an expression over the hold's own row in [h]'s table, whose id is [id]; this file's text,
   * never input) to the counter [t] is held on, only right after a statement that changed one row: the hold's move from
   * one state to the next, so a call made twice, or after another one, changes nothing. Bought hours count down.
   */
  const onCounter = (h: Holds, id: string, t: HeldOn, amount: string) => {
    const of = `(SELECT ${amount} FROM ${h.table} WHERE ${h.key} = ?1)`;
    return t.bucket === "free"
      ? db.prepare(`UPDATE usage SET seconds = seconds + ${of} WHERE device = ?2 AND month = ?3 AND changes() = 1`).bind(id, t.device, t.month)
      : t.bucket === "grant"
      ? db.prepare(`UPDATE grant_usage SET seconds = seconds + ${of} WHERE grant_id = ?2 AND month = ?3 AND changes() = 1`).bind(id, t.grant_id, t.month)
      : t.bucket === "sub"
      ? db.prepare(`UPDATE subscription_usage SET seconds = seconds + ${of} WHERE token = ?2 AND period = ?3 AND changes() = 1`)
          .bind(id, t.sub_token, t.sub_period)
      : db.prepare(`UPDATE credit SET seconds = seconds - ${of} WHERE device = ?2 AND changes() = 1`).bind(id, t.device);
  };
  const onTakeCounter = (t: TakeRow, amount: string) => onCounter(TAKES, t.take, t, amount);
  const takeRow = (where: string, value: string) =>
    db.prepare(`SELECT * FROM yiddish_takes WHERE ${where} = ?`).bind(value).first<TakeRow>();
  /**
   * For account's batch: gives back, once, what [device]'s holds in [h]'s table made before [before] (ms) still hold, on
   * the counter each is held on, and marks them expired (settleTake and settle still count one whose result comes). For
   * recordings, also deletes the settled rows of recordings named by the phone that no retry can still mean.
   */
  const expire = (h: Holds, device: string, before: number) => {
    const stale = (bucket: string, cols = "1") => `SELECT ${cols} FROM ${h.table} WHERE device = ?1 AND state = 'held' ` +
      `AND created_at < ?2 AND bucket = '${bucket}'`;
    const sum = (bucket: string, match: string) => `(SELECT sum(held) FROM ${h.table} WHERE device = ?1 AND state = 'held' ` +
      `AND created_at < ?2 AND bucket = '${bucket}' AND ${match})`;
    const statements = [
      db.prepare(`UPDATE usage SET seconds = seconds - ${sum("free", "month = usage.month")} ` +
        `WHERE device = ?1 AND month IN (${stale("free", "month")})`),
      db.prepare(`UPDATE grant_usage SET seconds = seconds - ${sum("grant", "grant_id = grant_usage.grant_id AND month = grant_usage.month")} ` +
        `WHERE (grant_id, month) IN (${stale("grant", "grant_id, month")})`),
      db.prepare(`UPDATE subscription_usage SET seconds = seconds - ` +
        `${sum("sub", "sub_token = subscription_usage.token AND sub_period = subscription_usage.period")} ` +
        `WHERE (token, period) IN (${stale("sub", "sub_token, sub_period")})`),
      db.prepare(`UPDATE credit SET seconds = seconds + ${sum("credit", "1")} WHERE device = ?1 AND EXISTS (${stale("credit")})`),
      db.prepare(`UPDATE ${h.table} SET state = 'expired' WHERE device = ?1 AND state = 'held' AND created_at < ?2`),
    ].map((s) => s.bind(device, before));
    // A settled row of a recording the phone named is kept for the same recording sent again (RECORDING_REUSE_MS), then
    // deleted here. Rows from before the phone named them (recording null) are kept as before, until their settle.
    if (h.table === "recording_holds") statements.push(
      db.prepare("DELETE FROM recording_holds WHERE device = ?1 AND state = 'settled' AND recording IS NOT NULL " +
        "AND settled_at < ?2").bind(device, before - RECORDING_REUSE_MS));
    return statements;
  };
  /** The counter statement of a recording's hold (claim), or null when [h] can't be held on its bucket. */
  const holdCounter = (h: Hold, limit: number | null) =>
    h.bucket === "free" ? db.prepare("INSERT INTO usage (device, month, seconds) VALUES (?1, ?2, ?3) ON CONFLICT (device, month) " +
      "DO UPDATE SET seconds = seconds + excluded.seconds WHERE usage.seconds < ?4").bind(h.device, h.month, h.seconds, limit)
    : h.bucket === "grant" && h.grant ? db.prepare("INSERT INTO grant_usage (grant_id, month, seconds) VALUES (?1, ?2, ?3) " +
      "ON CONFLICT (grant_id, month) DO UPDATE SET seconds = seconds + excluded.seconds WHERE ?4 IS NULL OR grant_usage.seconds < ?4")
      .bind(h.grant.id, h.month, h.seconds, limit)
    : h.bucket === "sub" && h.sub ? db.prepare("INSERT INTO subscription_usage (token, period, seconds) VALUES (?1, ?2, ?3) " +
      "ON CONFLICT (token, period) DO UPDATE SET seconds = seconds + excluded.seconds WHERE subscription_usage.seconds < ?4")
      .bind(h.sub.token, h.sub.period ?? h.sub.expiry, h.seconds, limit)
    // Bought hours may go below zero while held, and after (charge, addTopup).
    : h.bucket === "credit" ? db.prepare("UPDATE credit SET seconds = seconds - ?1 WHERE device = ?2 AND seconds > 0").bind(h.seconds, h.device)
    : null;
  /** Where [h] is held, as its row says it (HeldOn). */
  const heldOn = (h: Hold): HeldOn => ({ device: h.device, month: h.month, bucket: h.bucket, grant_id: h.grant?.id ?? null,
    sub_token: h.sub?.token ?? null, sub_period: h.sub ? h.sub.period ?? h.sub.expiry : null });
  const charge = async (device: string, month: string, bucket: Bucket, seconds: number, sub: Sub | null, grant?: Grant | null) => {
    if (bucket === "grant" && grant) await add("grant_usage", ["grant_id", "month"], [grant.id, month], seconds);
    else if (bucket === "free") await add("usage", ["device", "month"], [device, month], seconds);
    else if (bucket === "sub" && sub) await add("subscription_usage", ["token", "period"], [sub.token, sub.period ?? sub.expiry], seconds);
    else if (bucket === "credit") {
      // Not floored at zero here (Codex review of 52c15aa): another recording's hold may still be out in the same
      // balance, and clipping it gave hours nobody bought once that recording was given back. addTopup floors.
      await db.prepare("UPDATE credit SET seconds = seconds - ? WHERE device = ?").bind(seconds, device).run();
    }
  };
  /**
   * The row of [device]'s recording named [recording], or null. Its counter placement (bucket, grant, subscription and
   * month) is where its time really is, which a retry must use: the account may have changed since the first try.
   */
  const recordingRow = (device: string, recording: string) =>
    // charged too: without it a counted recording looked counted-nothing, so its ID could type a longer one free.
    db.prepare("SELECT id, device, month, bucket, grant_id, sub_token, sub_period, held, charged, state, created_at, recording " +
      "FROM recording_holds WHERE device = ? AND recording = ?").bind(device, recording).first<HoldRow>();
  /** A row of recording_holds as a Hold; product and who are not needed to count it (settle). */
  const holdOf = (r: HoldRow): Hold => ({ id: r.id, device: r.device, month: r.month, bucket: r.bucket, seconds: r.held,
    sub: r.sub_token == null ? null : { token: r.sub_token, product: "", expiry: r.sub_period ?? 0, period: r.sub_period },
    grant: r.grant_id == null ? null : { id: r.grant_id, who: "", seconds: null, used: 0, device: null },
    at: r.created_at, recording: r.recording });
  /**
   * How a row found for the same recording stands: held (settle it), settled (counted something: send it, count
   * nothing), or expired / settled with nothing (given back, or no model typed it: a late settle counts all of it, once).
   */
  const claimOf = (r: HoldRow): Claim => r.state === "settled" && (r.charged ?? 0) > 0
    ? { kind: "settled", seconds: r.held } : { kind: "reused", hold: holdOf(r), charged: r.charged };
  return {
    async account(device, month, code, stale) {
      // One round trip for everything a recording needs, with the phone's expired holds given back first.
      const reads = [
        db.prepare("SELECT seconds FROM usage WHERE device = ? AND month = ?").bind(device, month),
        db.prepare("SELECT tier, models FROM models"),
        db.prepare(
          "SELECT s.token, s.product, s.expiry, s.state, s.checked, coalesce(s.period, s.expiry) AS period, " +
          "coalesce(u.seconds, 0) AS used FROM subscription_devices d " +
          "JOIN subscriptions s ON s.token = d.token " +
          "LEFT JOIN subscription_usage u ON u.token = s.token AND u.period = coalesce(s.period, s.expiry) " +
          "WHERE d.device = ? ORDER BY s.expiry DESC LIMIT 1").bind(device),
        db.prepare("SELECT seconds FROM credit WHERE device = ?").bind(device),
        // The code's grant first, else the phone's own.
        db.prepare("SELECT g.id, g.who, g.seconds, g.device, coalesce(u.seconds, 0) AS used FROM grants g " +
          "LEFT JOIN grant_usage u ON u.grant_id = g.id AND u.month = ? WHERE g.code = ? OR g.device = ? " +
          "ORDER BY g.device IS NULL DESC LIMIT 1").bind(month, code ?? "", device),
      ];
      const expired = stale == null ? [] : [...expire(TAKES, device, stale.takes), ...expire(RECORDINGS, device, stale.recordings)];
      let results: D1Result[];
      try {
        results = (await db.batch([...expired, ...reads])).slice(expired.length);
      } catch (e) {
        // A database without yiddish_takes or recording_holds yet, or without the columns added to recording_holds
        // (schema.sql, both added before the deploy) gives none back.
        if (!expired.length || (!noTable(e) && !noColumn(e))) throw e;
        results = await db.batch(reads);
      }
      const [free, models, sub, credit, grant] = results;
      const tiers = Object.fromEntries((models.results as { tier: string; models: string }[]).map((r) => [r.tier, r.models]));
      return {
        freeUsed: (free.results[0] as { seconds: number } | undefined)?.seconds ?? 0,
        grant: (grant.results[0] as Grant | undefined) ?? null,
        models: { free: parseModels(tiers.free, DEFAULT_MODELS.free), paid: parseModels(tiers.paid, DEFAULT_MODELS.paid) },
        sub: (sub.results[0] as (Sub & { used: number }) | undefined) ?? null,
        credit: (credit.results[0] as { seconds: number } | undefined)?.seconds ?? 0,
      };
    },
    async claim(h, limit) {
      // An upsert whose update runs only under the limit: no row changes (meta.changes 0) once nothing is left. The hold's
      // row is written only when it held (changes() is the counter's), in one transaction.
      const holdOnce = async (withRecording: boolean): Promise<Claim | null> => {
        const counter = holdCounter(h, limit);
        if (!counter) return null;
        const t = heldOn(h);
        const row = withRecording
          ? db.prepare("INSERT INTO recording_holds (id, device, recording, month, bucket, grant_id, sub_token, sub_period, " +
            "held, state, created_at) SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, 'held', ? WHERE changes() = 1")
            .bind(h.id, t.device, h.recording ?? null, t.month, t.bucket, t.grant_id, t.sub_token, t.sub_period, h.seconds, h.at)
          : db.prepare("INSERT INTO recording_holds (id, device, month, bucket, grant_id, sub_token, sub_period, held, state, " +
            "created_at) SELECT ?, ?, ?, ?, ?, ?, ?, ?, 'held', ? WHERE changes() = 1")
            .bind(h.id, t.device, t.month, t.bucket, t.grant_id, t.sub_token, t.sub_period, h.seconds, h.at);
        try {
          const [held] = await db.batch([counter, row]);
          return (held.meta.changes ?? 0) > 0 ? { kind: "held", hold: h } : null;
        } catch (e) {
          if (withRecording && (noColumn(e) || noTable(e))) return holdOnce(false);
          // Another request for the same recording claimed it at the same moment: its row (and its hold) is the one.
          if (withRecording && /unique constraint/i.test(String((e as Error | null)?.message ?? e))) {
            const prior = await recordingRow(h.device, h.recording!).catch(() => null);
            if (prior) return claimOf(prior);
          }
          // A database without recording_holds yet (schema.sql): the hold alone, as before.
          if (!noTable(e)) throw e;
          const held = await counter.run();
          return (held.meta.changes ?? 0) > 0 ? { kind: "held", hold: h } : null;
        }
      };
      // The phone's own name for the recording: a retry of it finds the first try's row, held or counted, and never
      // holds it twice (review 2026-12-07). A retry can't be longer than the hold the first try took, bar one second
      // (see handle): a row that counted nothing may be, since the WAV fallback sends the untrimmed audio.
      if (h.recording) {
        let prior: HoldRow | null;
        try {
          prior = await recordingRow(h.device, h.recording);
        } catch (e) {
          if (!noColumn(e) && !noTable(e)) throw e;
          return holdOnce(false);
        }
        if (prior) {
          const uncharged = prior.state === "settled" && (prior.charged ?? 0) === 0;
          if (!uncharged && h.seconds > prior.held + 1) return null;
          return claimOf(prior);
        }
      }
      return holdOnce(!!h.recording);
    },
    async claimed(device, recording) {
      try {
        const row = await recordingRow(device, recording);
        return row ? claimOf(row) : null;
      } catch (e) {
        // A database without recording_holds yet, or without the column (schema.sql): no row to find.
        if (!noColumn(e) && !noTable(e)) throw e;
        return null;
      }
    },
    async settle(h, seconds) {
      // Held: what was typed in place of the hold. Expired (given back since, account): all of it. Settled with nothing
      // (no model typed it, so the app tried again): all of what the retry measured. One transaction, so a give-back
      // just before it is seen, and a second call changes nothing. A row of a recording the phone named stays for a
      // retry (the same X-Recording-Id); the others go with the count.
      const at = Date.now();
      const moved = (from: string) => db.prepare("UPDATE recording_holds SET state = 'settled', charged = ?1, settled_at = ?2 " +
        "WHERE id = ?3 AND state = ?4").bind(seconds, at, h.id, from);
      // A retry after a try that counted nothing charges the one count, once: its row's charge is still 0.
      const movedFree = db.prepare("UPDATE recording_holds SET state = 'settled', charged = ?1, settled_at = ?2 " +
        "WHERE id = ?3 AND state = 'settled' AND charged = 0").bind(seconds, at, h.id);
      const t = heldOn(h);
      try {
        await db.batch([moved("held"), onCounter(RECORDINGS, h.id, t, "charged - held"),
          moved("expired"), onCounter(RECORDINGS, h.id, t, "charged"),
          movedFree, onCounter(RECORDINGS, h.id, t, "charged"),
          db.prepare("DELETE FROM recording_holds WHERE id = ? AND state = 'settled' AND recording IS NULL").bind(h.id)]);
      } catch (e) {
        // A database without recording_holds yet, or without the columns added to it (schema.sql): as before.
        if (!noTable(e) && !noColumn(e)) throw e;
        if (seconds !== h.seconds) await charge(h.device, h.month, h.bucket, seconds - h.seconds, h.sub, h.grant);
      }
    },
    charge,
    async saveSubscription(device, sub) {
      await db.batch([
        // usagePeriod: a new row, or a paid renewal, counts in its expiry; a grace period keeps the stored month.
        db.prepare("INSERT INTO subscriptions (token, product, expiry, state, checked, period) VALUES (?, ?, ?, ?, ?, ?) " +
          "ON CONFLICT (token) DO UPDATE SET product = excluded.product, expiry = excluded.expiry, state = excluded.state, " +
          "checked = excluded.checked, period = CASE WHEN excluded.state = 'IN_GRACE_PERIOD' " +
          "THEN coalesce(subscriptions.period, subscriptions.expiry) ELSE excluded.expiry END")
          .bind(sub.token, sub.product, sub.expiry, sub.state ?? null, sub.checked ?? null, sub.expiry),
        db.prepare("INSERT OR IGNORE INTO subscription_devices (device, token) VALUES (?, ?)").bind(device, sub.token),
      ]);
    },
    async addTopup(token, device, seconds, now) {
      // One transaction, the hours added only when this call counted the top-up (changes() is the insert's), so a
      // failure between the two can't leave it counted without its hours (review, 2026-11-25: then every later
      // send of the purchase was ignored as already counted, and the 4 hours bought were never added).
      const [counted] = await db.batch([
        db.prepare("INSERT OR IGNORE INTO topups (token, device, seconds, created_at) VALUES (?, ?, ?, ?)").bind(token, device, seconds, now),
        db.prepare("INSERT INTO credit (device, seconds) SELECT ?, ? WHERE changes() = 1 " +
          "ON CONFLICT (device) DO UPDATE SET seconds = max(0, seconds) + excluded.seconds").bind(device, seconds),
      ]);
      return (counted.meta.changes ?? 0) > 0;
    },
    async topupsChecked(device) {
      const row = await db.prepare("SELECT min(coalesce(checked, created_at)) AS at FROM topups WHERE device = ? AND voided IS NULL")
        .bind(device).first<{ at: number | null }>();
      return row?.at ?? null;
    },
    async staleTopups(device, before) {
      const rows = await db.prepare("SELECT token FROM topups WHERE device = ? AND voided IS NULL AND coalesce(checked, created_at) < ?")
        .bind(device, before).all<{ token: string }>();
      return rows.results.map((r) => r.token);
    },
    async takeBackTopups(voided, now, since, device) {
      // One transaction: a top-up already taken back, or one this server never counted, changes nothing.
      // What is left of the refunded top-up itself, with the oldest bought hours used first: the phone's balance less the
      // top-ups bought after it, never more than its own hours or below zero (third review, 2026-11-25: its whole 4 hours
      // came off the balance, so a top-up used up and then refunded took the hours of one bought after it).
      const results = await db.batch([
        ...voided.flatMap((token) => [
          db.prepare("UPDATE credit SET seconds = seconds - min((SELECT seconds FROM topups WHERE token = ?1 AND voided IS NULL), " +
            "max(0, seconds - (SELECT coalesce(sum(t.seconds), 0) FROM topups t JOIN topups v ON v.token = ?1 " +
            "WHERE t.device = v.device AND t.voided IS NULL AND t.token != v.token AND " +
            "(t.created_at > v.created_at OR (t.created_at = v.created_at AND t.token > v.token))))) " +
            "WHERE device = (SELECT device FROM topups WHERE token = ?1 AND voided IS NULL)").bind(token),
          db.prepare("UPDATE topups SET voided = ? WHERE token = ? AND voided IS NULL").bind(now, token),
        ]),
        // Another phone's top-up last checked before [since] stays unchecked until that phone asks about it itself.
        db.prepare("UPDATE topups SET checked = ? WHERE voided IS NULL AND (coalesce(checked, created_at) >= ? OR device = ?)")
          .bind(now, since, device),
      ]);
      return results.filter((_, i) => i % 2 === 1 && i < voided.length * 2).reduce((n, r) => n + (r.meta.changes ?? 0), 0);
    },
    async holdTake(take, device, month, bucket, seconds, limit, sub, grant, now) {
      // The counter changes only when all of [seconds] fit (an upsert whose insert and update both check), and the
      // take's row is written only when it did (changes() is the counter's), in one transaction.
      const counter =
        bucket === "free" ? db.prepare("INSERT INTO usage (device, month, seconds) SELECT ?1, ?2, ?3 WHERE ?3 <= ?4 " +
          "ON CONFLICT (device, month) DO UPDATE SET seconds = seconds + excluded.seconds WHERE usage.seconds + excluded.seconds <= ?4")
          .bind(device, month, seconds, limit)
        : bucket === "grant" && grant ? db.prepare("INSERT INTO grant_usage (grant_id, month, seconds) SELECT ?1, ?2, ?3 " +
          "WHERE ?4 IS NULL OR ?3 <= ?4 ON CONFLICT (grant_id, month) DO UPDATE SET seconds = seconds + excluded.seconds " +
          "WHERE ?4 IS NULL OR grant_usage.seconds + excluded.seconds <= ?4").bind(grant.id, month, seconds, limit)
        : bucket === "sub" && sub ? db.prepare("INSERT INTO subscription_usage (token, period, seconds) SELECT ?1, ?2, ?3 WHERE ?3 <= ?4 " +
          "ON CONFLICT (token, period) DO UPDATE SET seconds = seconds + excluded.seconds " +
          "WHERE subscription_usage.seconds + excluded.seconds <= ?4").bind(sub.token, sub.period ?? sub.expiry, seconds, limit)
        : bucket === "credit" ? db.prepare("UPDATE credit SET seconds = seconds - ?1 WHERE device = ?2 AND seconds >= ?1").bind(seconds, device)
        : null;
      if (!counter) return false;
      const [, row] = await db.batch([counter,
        db.prepare("INSERT INTO yiddish_takes (take, device, month, bucket, grant_id, sub_token, sub_period, held, state, created_at) " +
          "SELECT ?, ?, ?, ?, ?, ?, ?, ?, 'held', ? WHERE changes() = 1")
          .bind(take, device, month, bucket, grant?.id ?? null, sub?.token ?? null, sub ? sub.period ?? sub.expiry : null, seconds, now),
      ]);
      return (row.meta.changes ?? 0) > 0;
    },
    async settleTake(take, seconds, job) {
      const t = await takeRow("take", take);
      if (!t || (t.state !== "held" && t.state !== "expired")) return false;
      // All of [seconds], on bought hours too (third review, 2026-11-25: capped at the hold plus what other holds left, a
      // take that ran over its hold while a normal recording's time was held went partly free). Held: in place of the
      // hold. Expired (its hold given back since, account): all of it. One batch, so an expiry just before it is seen.
      const moved = (from: string) => db.prepare("UPDATE yiddish_takes SET state = 'charged', job = ?2, charged = ?1 " +
        "WHERE take = ?3 AND state = ?4").bind(seconds, job, take, from);
      const [held, , expired] = await db.batch([moved("held"), onTakeCounter(t, "charged - held"),
                                                moved("expired"), onTakeCounter(t, "charged")]);
      return (held.meta.changes ?? 0) + (expired.meta.changes ?? 0) > 0;
    },
    async releaseTake(take) {
      const t = await takeRow("take", take);
      if (!t || t.state !== "held") return false;
      const [moved] = await db.batch([
        db.prepare("UPDATE yiddish_takes SET state = 'released' WHERE take = ? AND state = 'held'").bind(take),
        onTakeCounter(t, "-held"),
      ]);
      return (moved.meta.changes ?? 0) > 0;
    },
    async refundJob(job) {
      const t = await takeRow("job", job);
      if (!t || t.state !== "charged") return false;
      const [moved] = await db.batch([
        db.prepare("UPDATE yiddish_takes SET state = 'refunded' WHERE take = ? AND state = 'charged'").bind(t.take),
        onTakeCounter(t, "-charged"),
      ]);
      return (moved.meta.changes ?? 0) > 0;
    },
    async failedCheck(device, r, now) {
      await db.prepare("INSERT INTO failed_checks (device, model, android, app_version, reason, first_seen, last_seen, count) " +
        "VALUES (?, ?, ?, ?, ?, ?, ?, 1) ON CONFLICT (device) DO UPDATE SET model = excluded.model, android = excluded.android, " +
        "app_version = excluded.app_version, reason = excluded.reason, last_seen = excluded.last_seen, count = count + 1")
        .bind(device, r.model, r.android, r.app_version, r.reason, now, now).run();
    },
    async passedCheck(device) {
      await db.prepare("DELETE FROM failed_checks WHERE device = ? AND NOT EXISTS (SELECT 1 FROM grants WHERE device = ?)")
        .bind(device, device).run();
    },
  };
}
