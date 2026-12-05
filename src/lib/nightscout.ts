/**
 * Nightscout API v1 read-only client with smart auth (JWT, access token, SHA-1 secret),
 * adaptive time-chunked pagination (no 10k truncation on multi-month queries),
 * AAPS Profile Switch active-profile resolution, and short-lived in-memory TTL caching.
 */

import axios, { AxiosRequestConfig } from 'axios';
import crypto from 'node:crypto';
import {
  entriesSchema,
  Entry,
  profilesSchema,
  ProfileRecord,
  treatmentsSchema,
  Treatment,
} from './schemas.js';

interface CacheItem<T> {
  data: T;
  expiresAt: number;
}

export interface RangePaginationOptions {
  chunkDays?: number;
  maxPerChunk?: number;
}

export interface ResolvedProfileInfo {
  profileName: string;
  staticDefaultProfile: string;
  resolvedFrom: 'explicit' | 'profile_switch' | 'default_profile';
  recentProfileSwitches: Array<{
    at: string;
    profile: string;
    percentage: number;
    durationMinutes: number;
  }>;
}

const DEFAULT_CACHE_TTL_MS = 60_000;
const MIN_BISECT_MS = 60 * 60 * 1000; // 1 hour floor for adaptive bisection

export function stripPercentageSuffix(profileName: string): string {
  return profileName.replace(/\s*\(\d+%\)\s*$/, '').trim();
}

export class NightscoutClient {
  private readonly nightscoutUrl: string;
  private readonly apiToken?: string;
  private readonly cacheTtlMs: number;
  private readonly cache = new Map<string, CacheItem<unknown>>();

  constructor(
    nightscoutUrl: string,
    apiToken?: string,
    cacheTtlMs: number = DEFAULT_CACHE_TTL_MS,
  ) {
    this.nightscoutUrl = nightscoutUrl.replace(/\/+$/, '');
    this.apiToken = apiToken?.trim() || undefined;
    this.cacheTtlMs = cacheTtlMs;
  }

  public clearCache(): void {
    this.cache.clear();
  }

  private buildAuthConfig(params: Record<string, unknown> = {}): AxiosRequestConfig {
    const headers: Record<string, string> = {};
    const finalParams: Record<string, unknown> = { ...params };

    if (this.apiToken) {
      if (this.apiToken.includes('.')) {
        headers['Authorization'] = `Bearer ${this.apiToken}`;
      } else if (/^[a-f0-9]{40}$/i.test(this.apiToken)) {
        headers['api-secret'] = this.apiToken;
      } else if (/^[a-z0-9_]+-[a-f0-9]{12,}$/i.test(this.apiToken)) {
        finalParams['token'] = this.apiToken;
      } else {
        headers['api-secret'] = crypto
          .createHash('sha1')
          .update(this.apiToken)
          .digest('hex');
      }
    }

    return {
      params: finalParams,
      headers,
      timeout: 30_000,
    };
  }

  private getCached<T>(key: string): T | null {
    const item = this.cache.get(key);
    if (item && item.expiresAt > Date.now()) {
      return item.data as T;
    }
    return null;
  }

  private setCached<T>(key: string, data: T): void {
    if (this.cacheTtlMs <= 0) return;
    this.cache.set(key, { data, expiresAt: Date.now() + this.cacheTtlMs });
  }

  public async getEntries(
    count: number = 100,
    find?: { [key: string]: unknown },
  ): Promise<Entry[]> {
    const params: Record<string, unknown> = { count };
    if (find) {
      Object.keys(find).forEach((key) => {
        params[`find[${key}]`] = find[key];
      });
    }

    const response = await axios.get(
      `${this.nightscoutUrl}/api/v1/entries.json`,
      this.buildAuthConfig(params),
    );

    const validatedEntries = entriesSchema.parse(response.data);
    for (const entry of validatedEntries) {
      if (!entry.dateString) {
        entry.dateString = new Date(entry.date).toISOString();
      }
    }
    return validatedEntries;
  }

  private async fetchEntriesChunk(
    fromMs: number,
    toMs: number,
    maxPerChunk: number,
  ): Promise<Entry[]> {
    const response = await axios.get(
      `${this.nightscoutUrl}/api/v1/entries/sgv.json`,
      this.buildAuthConfig({
        'find[date][$gte]': fromMs,
        'find[date][$lte]': toMs,
        count: maxPerChunk,
      }),
    );

    const validated = entriesSchema.parse(response.data);
    if (validated.length >= maxPerChunk && toMs - fromMs > MIN_BISECT_MS) {
      const midMs = Math.floor((fromMs + toMs) / 2);
      const [left, right] = await Promise.all([
        this.fetchEntriesChunk(fromMs, midMs, maxPerChunk),
        this.fetchEntriesChunk(midMs + 1, toMs, maxPerChunk),
      ]);
      return [...left, ...right];
    }
    return validated;
  }

  public async fetchEntriesRange(
    from: Date,
    to: Date,
    options: RangePaginationOptions = {},
  ): Promise<Entry[]> {
    const fromMs = from.getTime();
    const toMs = to.getTime();
    const chunkDays = options.chunkDays ?? 30;
    const maxPerChunk = options.maxPerChunk ?? 25000;
    const cacheKey = `entries:${fromMs}:${toMs}:${chunkDays}:${maxPerChunk}`;
    const cached = this.getCached<Entry[]>(cacheKey);
    if (cached) return cached;

    const chunkMs = chunkDays * 24 * 60 * 60 * 1000;
    const raw: Entry[] = [];
    for (let start = fromMs; start <= toMs; start += chunkMs) {
      const end = Math.min(toMs, start + chunkMs);
      const batch = await this.fetchEntriesChunk(start, end, maxPerChunk);
      raw.push(...batch);
      if (end >= toMs) break;
    }

    const deduped = new Map<string, Entry>();
    for (const e of raw) {
      if (e.date < fromMs || e.date > toMs || typeof e.sgv !== 'number' || e.sgv <= 0) {
        continue;
      }
      const key = e._id || `${e.date}:${e.sgv}`;
      if (!deduped.has(key)) {
        deduped.set(key, {
          ...e,
          dateString: e.dateString || new Date(e.date).toISOString(),
        });
      }
    }

    const sorted = Array.from(deduped.values()).sort((a, b) => a.date - b.date);
    this.setCached(cacheKey, sorted);
    return sorted;
  }

  public async getTreatments(
    count: number = 100,
    find?: { [key: string]: unknown },
  ): Promise<Treatment[]> {
    const params: Record<string, unknown> = { count };
    if (find) {
      Object.keys(find).forEach((key) => {
        params[`find[${key}]`] = find[key];
      });
    }

    const response = await axios.get(
      `${this.nightscoutUrl}/api/v1/treatments.json`,
      this.buildAuthConfig(params),
    );

    return treatmentsSchema.parse(response.data);
  }

  private async fetchTreatmentsChunk(
    fromMs: number,
    toMs: number,
    maxPerChunk: number,
  ): Promise<Treatment[]> {
    const response = await axios.get(
      `${this.nightscoutUrl}/api/v1/treatments.json`,
      this.buildAuthConfig({
        'find[created_at][$gte]': new Date(fromMs).toISOString(),
        'find[created_at][$lte]': new Date(toMs).toISOString(),
        count: maxPerChunk,
      }),
    );

    const validated = treatmentsSchema.parse(response.data);
    if (validated.length >= maxPerChunk && toMs - fromMs > MIN_BISECT_MS) {
      const midMs = Math.floor((fromMs + toMs) / 2);
      const [left, right] = await Promise.all([
        this.fetchTreatmentsChunk(fromMs, midMs, maxPerChunk),
        this.fetchTreatmentsChunk(midMs + 1, toMs, maxPerChunk),
      ]);
      return [...left, ...right];
    }
    return validated;
  }

  public async fetchTreatmentsRange(
    from: Date,
    to: Date,
    options: RangePaginationOptions = {},
  ): Promise<Treatment[]> {
    const fromMs = from.getTime();
    const toMs = to.getTime();
    const chunkDays = options.chunkDays ?? 14;
    const maxPerChunk = options.maxPerChunk ?? 8000;
    const cacheKey = `treatments:${fromMs}:${toMs}:${chunkDays}:${maxPerChunk}`;
    const cached = this.getCached<Treatment[]>(cacheKey);
    if (cached) return cached;

    const chunkMs = chunkDays * 24 * 60 * 60 * 1000;
    const raw: Treatment[] = [];
    for (let start = fromMs; start <= toMs; start += chunkMs) {
      const end = Math.min(toMs, start + chunkMs);
      const batch = await this.fetchTreatmentsChunk(start, end, maxPerChunk);
      raw.push(...batch);
      if (end >= toMs) break;
    }

    const deduped = new Map<string, Treatment>();
    for (const t of raw) {
      const ts = t.date || new Date(t.created_at).getTime();
      if (!Number.isFinite(ts) || ts < fromMs || ts > toMs) continue;
      const key =
        t._id ||
        `${t.created_at}|${t.eventType}|${t.insulin ?? ''}|${t.carbs ?? ''}|${t.rate ?? ''}|${t.duration ?? ''}`;
      if (!deduped.has(key)) {
        deduped.set(key, t);
      }
    }

    const sorted = Array.from(deduped.values()).sort((a, b) => {
      const ta = a.date || new Date(a.created_at).getTime();
      const tb = b.date || new Date(b.created_at).getTime();
      return ta - tb;
    });

    this.setCached(cacheKey, sorted);
    return sorted;
  }

  public async getProfiles(count: number = 10): Promise<ProfileRecord[]> {
    const cacheKey = `profiles:${count}`;
    const cached = this.getCached<ProfileRecord[]>(cacheKey);
    if (cached) return cached;

    const response = await axios.get(
      `${this.nightscoutUrl}/api/v1/profile.json`,
      this.buildAuthConfig({ count }),
    );

    const validated = profilesSchema.parse(response.data);
    this.setCached(cacheKey, validated);
    return validated;
  }

  public async resolveActiveProfile(
    latestProfile: ProfileRecord,
    explicitName?: string,
  ): Promise<ResolvedProfileInfo> {
    const staticDefaultProfile = latestProfile.defaultProfile;
    let recentSwitches: ResolvedProfileInfo['recentProfileSwitches'] = [];

    if (typeof this.getTreatments === 'function') {
      try {
        const switches = await this.getTreatments(25, { eventType: 'Profile Switch' });
        recentSwitches = switches
          .filter((s) => typeof (s as Record<string, unknown>).profile === 'string')
          .map((s) => {
            const rec = s as Record<string, unknown>;
            return {
              at: s.created_at,
              profile: String(rec.profile),
              percentage: Number(rec.percentage ?? 100),
              durationMinutes: Number(s.duration ?? 0),
            };
          });
      } catch {
        // Non-fatal: fall back to static defaultProfile if treatments query fails
      }
    }

    if (explicitName && latestProfile.store[explicitName]) {
      return {
        profileName: explicitName,
        staticDefaultProfile,
        resolvedFrom: 'explicit',
        recentProfileSwitches: recentSwitches.slice(0, 8),
      };
    }

    // 1. Prefer the most recent permanent (duration === 0) Profile Switch present in store
    for (const sw of recentSwitches) {
      if (sw.durationMinutes === 0) {
        const base = stripPercentageSuffix(sw.profile);
        if (latestProfile.store[base]) {
          return {
            profileName: base,
            staticDefaultProfile,
            resolvedFrom: 'profile_switch',
            recentProfileSwitches: recentSwitches.slice(0, 8),
          };
        }
      }
    }

    // 2. Otherwise strip temporary "(NN%)" suffix from the most recent Profile Switch
    for (const sw of recentSwitches) {
      const base = stripPercentageSuffix(sw.profile);
      if (latestProfile.store[base]) {
        return {
          profileName: base,
          staticDefaultProfile,
          resolvedFrom: 'profile_switch',
          recentProfileSwitches: recentSwitches.slice(0, 8),
        };
      }
    }

    return {
      profileName: staticDefaultProfile,
      staticDefaultProfile,
      resolvedFrom: 'default_profile',
      recentProfileSwitches: recentSwitches.slice(0, 8),
    };
  }
}
