/**
 * Zod schemas for Nightscout API v1 data.
 * Uses .passthrough() so loop/AAPS/OpenAPS fields (temp basals, rates, durations, etc.) are preserved.
 */

import { z } from 'zod';

export const entrySchema = z
  .object({
    _id: z.string().optional(),
    type: z.string().optional().default('sgv'),
    dateString: z.string().optional(),
    date: z.coerce.number(),
    sgv: z.coerce.number().optional(),
    direction: z.string().optional(),
    noise: z.coerce.number().optional(),
    filtered: z.coerce.number().optional(),
    unfiltered: z.coerce.number().optional(),
    rssi: z.coerce.number().optional(),
  })
  .passthrough();

export const entriesSchema = z.array(entrySchema);

export type Entry = z.infer<typeof entrySchema>;

export const treatmentSchema = z
  .object({
    _id: z.string().optional(),
    eventType: z.string().optional().default('Note'),
    created_at: z.string(),
    date: z.coerce.number().optional(),
    glucose: z.union([z.string(), z.number()]).optional(),
    glucoseType: z.string().optional(),
    carbs: z.coerce.number().nullable().optional().default(0),
    protein: z.coerce.number().nullable().optional(),
    fat: z.coerce.number().nullable().optional(),
    insulin: z.coerce.number().nullable().optional().default(0),
    units: z.string().optional(),
    rate: z.coerce.number().nullable().optional(),
    absolute: z.coerce.number().nullable().optional(),
    percent: z.coerce.number().nullable().optional(),
    duration: z.coerce.number().nullable().optional(),
    transmitterId: z.string().optional(),
    sensorCode: z.string().optional(),
    notes: z.string().optional(),
    enteredBy: z.string().optional(),
  })
  .passthrough();

export const treatmentsSchema = z.array(treatmentSchema);

export type Treatment = z.infer<typeof treatmentSchema>;

export const timeBasedValueSchema = z
  .object({
    time: z.string(),
    timeAsSeconds: z.coerce.number().optional(),
    value: z.coerce.number(),
  })
  .passthrough();

export type TimeBasedValue = z.infer<typeof timeBasedValueSchema>;

export const profileSettingsSchema = z
  .object({
    dia: z.coerce.number().optional().default(5),
    carbratio: z.array(timeBasedValueSchema).default([]),
    sens: z.array(timeBasedValueSchema).default([]),
    basal: z.array(timeBasedValueSchema).default([]),
    target_low: z.array(timeBasedValueSchema).default([]),
    target_high: z.array(timeBasedValueSchema).default([]),
    units: z.string().optional().default('mmol'),
    timezone: z.string().optional(),
  })
  .passthrough();

export type ProfileSettings = z.infer<typeof profileSettingsSchema>;

export const profileRecordSchema = z
  .object({
    _id: z.string().optional(),
    defaultProfile: z.string(),
    startDate: z.string(),
    date: z.coerce.number().optional(),
    created_at: z.string().optional(),
    store: z.record(profileSettingsSchema),
  })
  .passthrough();

export const profilesSchema = z.array(profileRecordSchema);

export type ProfileRecord = z.infer<typeof profileRecordSchema>;
