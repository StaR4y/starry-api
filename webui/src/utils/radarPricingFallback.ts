import type { ModelRadarModelEntry } from '@/types/api';

/**
 * 与后端 OfficialModelPricingService 一致的兜底官方价表（USD / 1M tokens: [input, output]）。
 * 后端返回 priceIndex / valueIndex 时直接使用后端实时值；仅在旧后端进程尚未重启时兜底计算。
 */
const OFFICIAL_FALLBACK_PRICES: Record<string, [number, number]> = {
  'gpt-6.3 astra': [8.0, 40.0],
  'gemini 4 carbon': [4.0, 20.0],
  'gemini 4 argon': [4.0, 20.0],
  'gemini 4 neon': [3.0, 15.0],
  'claude fable 5.1': [10.0, 50.0],
  'claude opus 5.5': [4.0, 20.0],
  'gemini 4 hydrogen': [1.5, 7.5],
  'claude opus 5': [5.0, 25.0],
  'muse wonder': [4.0, 20.0],
  'muse spark 1.3': [1.25, 4.25],
  'muse spark 1.2': [1.25, 4.25],
  'mimo-v2.6-pro': [0.43, 0.87],
  'qwen3.8-max': [2.0, 6.0],
  'glm-5.3-flash': [0.07, 0.25],
  'gemini helium': [1.5, 7.5],
  'claude opus 4.6': [5.0, 25.0],
  'gemini 3.8 flash': [0.5, 4.5],
  'claude fable 5': [10.0, 50.0],
  'gemini 3.7 flash': [0.5, 4.5],
  'claude opus 4.7': [5.0, 25.0],
  'gemini 3.5 flash': [1.13, 10.13],
  'gemini 3.1 pro preview': [2.0, 12.0],
  'gemini 3.6 flash': [0.5, 4.5],
  'gemini 3 pro': [2.0, 12.0],
  'claude fable 5.2': [8.0, 40.0],
  'glm-5.3': [1.4, 4.4],
  'kimi k3': [3.0, 15.0],
  'claude opus 5.6': [4.0, 20.0],
  'gpt-6.2 astra': [8.0, 40.0],
  'gpt-6 astra': [10.0, 50.0],
  'claude sonnet 5.6': [2.0, 10.0],
  'gpt-6.2 sol': [2.0, 10.0],
  'gpt-6.1 sol': [2.0, 10.0],
  'gpt-6.1 terra': [1.0, 5.0],
  'claude sonnet 5.5': [2.0, 10.0],
  'gpt-6 sol': [2.0, 10.0],
  'kimi k3.1 pro': [2.0, 10.0],
  'deepseek v4.1 flash 1214': [0.3, 1.2],
  'grok 4.6': [2.0, 6.0],
  'glm-5.4': [1.4, 4.4],
  'minimax-m3': [0.3, 1.2],
};

function round1(value: number) {
  return Math.round(value * 10) / 10;
}

function round2(value: number) {
  return Math.round(value * 100) / 100;
}

function baseKey(name: string) {
  return name.replace(/\s*\([^)]*\)\s*$/, '').trim().toLowerCase();
}

function computePriceIndex(blended: number) {
  const safe = Math.max(0.15, blended);
  const raw = 98.0 - 10.8 * Math.log2(safe / 0.2);
  return round1(Math.max(10, Math.min(99, raw)));
}

function computeValueIndex(capabilityScore: number, priceIndex: number) {
  const capNorm =
    capabilityScore > 200
      ? Math.max(10, Math.min(99, (capabilityScore - 1420) / 1.4))
      : Math.max(10, Math.min(99, capabilityScore));
  return round1(Math.max(10, Math.min(99, 0.55 * capNorm + 0.45 * priceIndex)));
}

function competitionRank(values: number[], target: number) {
  let higher = 0;
  for (const v of values) {
    if (v > target + 1e-6) higher += 1;
  }
  return higher + 1;
}

export function withRadarPricing(models: ModelRadarModelEntry[]): ModelRadarModelEntry[] {
  if (models.some((m) => m.priceIndex != null || m.valueIndex != null)) {
    return models;
  }

  const priceIndices: number[] = [];
  const valueIndices: number[] = [];
  const computed = models.map((model) => {
    const pair = OFFICIAL_FALLBACK_PRICES[baseKey(model.model)];
    if (!pair) return null;
    const [input, output] = pair;
    const blended = round2((3 * input + output) / 4);
    const priceIndex = computePriceIndex(blended);
    const valueIndex =
      model.sixDimAverage != null ? computeValueIndex(model.sixDimAverage, priceIndex) : null;
    priceIndices.push(priceIndex);
    if (valueIndex != null) valueIndices.push(valueIndex);
    return { input, output, blended, priceIndex, valueIndex };
  });

  return models.map((model, idx) => {
    const item = computed[idx];
    if (!item) return model;
    return {
      ...model,
      inputPricePerMTok: item.input,
      outputPricePerMTok: item.output,
      blendedPricePerMTok: item.blended,
      priceIndex: item.priceIndex,
      priceRank: competitionRank(priceIndices, item.priceIndex),
      valueIndex: item.valueIndex,
      valueRank: item.valueIndex != null ? competitionRank(valueIndices, item.valueIndex) : null,
    };
  });
}
