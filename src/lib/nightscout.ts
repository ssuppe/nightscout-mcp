/**
 * Nightscout API v1 read-only client with smart auth (JWT, access token, SHA-1 secret)
 * and short-lived in-memory TTL caching for rapid analytical follow-up queries.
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

const DEFAULT_CACHE_TTL_MS = 60_000;

export class NightscoutClient {
  private readonly nightscoutUrl: string;
  private readonly apiToken?: string;
  private readonly cacheTtlMs: number;
  private readonly cache = new Map<string, CacheItem<unknown>>();

  constructor(nightscoutUrl: string, apiToken?: string, cacheTtlMs: number = DEFAULT_CACHE_TTL_MS) {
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

  public async fetchEntriesRange(from: Date, to: Date): Promise<Entry[]> {
    const fromMs = from.getTime();
    const toMs = to.getTime();
    const cacheKey = `entries:${fromMs}:${toMs}`;
    const cached = this.getCached<Entry[]>(cacheKey);
    if (cached) return cached;

    const response = await axios.get(
      `${this.nightscoutUrl}/api/v1/entries/sgv.json`,
      this.buildAuthConfig({
        'find[date][$gte]': fromMs,
        'find[date][$lte]': toMs,
        count: 50000,
      }),
    );

    const validated = entriesSchema.parse(response.data);
    const filtered = validated
      .filter((e) => e.date >= fromMs && e.date <= toMs && typeof e.sgv === 'number' && e.sgv > 0)
      .map((e) => ({
        ...e,
        dateString: e.dateString || new Date(e.date).toISOString(),
      }))
      .sort((a, b) => a.date - b.date);

    this.setCached(cacheKey, filtered);
    return filtered;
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

  public async fetchTreatmentsRange(from: Date, to: Date): Promise<Treatment[]> {
    const fromMs = from.getTime();
    const toMs = to.getTime();
    const cacheKey = `treatments:${fromMs}:${toMs}`;
    const cached = this.getCached<Treatment[]>(cacheKey);
    if (cached) return cached;

    const response = await axios.get(
      `${this.nightscoutUrl}/api/v1/treatments.json`,
      this.buildAuthConfig({
        'find[created_at][$gte]': from.toISOString(),
        'find[created_at][$lte]': to.toISOString(),
        count: 10000,
      }),
    );

    const validated = treatmentsSchema.parse(response.data);
    const filtered = validated
      .filter((t) => {
        const ts = t.date || new Date(t.created_at).getTime();
        return Number.isFinite(ts) && ts >= fromMs && ts <= toMs;
      })
      .sort((a, b) => {
        const ta = a.date || new Date(a.created_at).getTime();
        const tb = b.date || new Date(b.created_at).getTime();
        return ta - tb;
      });

    this.setCached(cacheKey, filtered);
    return filtered;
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
}
