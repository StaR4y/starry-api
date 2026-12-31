export type ProviderBrand =
  | 'openai'
  | 'anthropic'
  | 'google'
  | 'gemini'
  | 'deepseek'
  | 'zhipu'
  | 'qwen'
  | 'kimi'
  | 'xai'
  | 'meta'
  | 'minimax'
  | 'mistral'
  | 'nvidia'
  | 'amazon'
  | 'tencent'
  | 'xiaomi'
  | 'bytedance'
  | 'github'
  | 'perplexity'
  | 'cohere'
  | 'other';

export interface ProviderBrandTheme {
  brand: ProviderBrand;
  color: string;
  secondary: string;
  softBg: string;
  border: string;
  solidText: string;
}

const THEMES: Record<ProviderBrand, ProviderBrandTheme> = {
  openai: {
    brand: 'openai',
    color: '#0d9488',
    secondary: '#10b981',
    softBg: 'rgba(13, 148, 136, 0.11)',
    border: 'rgba(13, 148, 136, 0.28)',
    solidText: '#ffffff',
  },
  anthropic: {
    brand: 'anthropic',
    color: '#d96b43',
    secondary: '#e88b5a',
    softBg: 'rgba(217, 107, 67, 0.11)',
    border: 'rgba(217, 107, 67, 0.28)',
    solidText: '#ffffff',
  },
  google: {
    brand: 'google',
    color: '#3b82f6',
    secondary: '#6366f1',
    softBg: 'rgba(59, 130, 246, 0.11)',
    border: 'rgba(59, 130, 246, 0.28)',
    solidText: '#4285f4',
  },
  gemini: {
    brand: 'gemini',
    color: '#7c5cdb',
    secondary: '#5b8def',
    softBg: 'rgba(124, 92, 219, 0.11)',
    border: 'rgba(124, 92, 219, 0.28)',
    solidText: '#ffffff',
  },
  deepseek: {
    brand: 'deepseek',
    color: '#4166dd',
    secondary: '#6384f6',
    softBg: 'rgba(65, 102, 221, 0.11)',
    border: 'rgba(65, 102, 221, 0.28)',
    solidText: '#ffffff',
  },
  zhipu: {
    brand: 'zhipu',
    color: '#4361ee',
    secondary: '#6d7dff',
    softBg: 'rgba(67, 97, 238, 0.11)',
    border: 'rgba(67, 97, 238, 0.28)',
    solidText: '#ffffff',
  },
  qwen: {
    brand: 'qwen',
    color: '#615ced',
    secondary: '#8a74f9',
    softBg: 'rgba(97, 92, 237, 0.11)',
    border: 'rgba(97, 92, 237, 0.28)',
    solidText: '#ffffff',
  },
  kimi: {
    brand: 'kimi',
    color: '#1e293b',
    secondary: '#475569',
    softBg: 'rgba(30, 41, 59, 0.1)',
    border: 'rgba(30, 41, 59, 0.24)',
    solidText: '#ffffff',
  },
  xai: {
    brand: 'xai',
    color: '#18181b',
    secondary: '#52525b',
    softBg: 'rgba(24, 24, 27, 0.1)',
    border: 'rgba(24, 24, 27, 0.24)',
    solidText: '#ffffff',
  },
  meta: {
    brand: 'meta',
    color: '#0866ff',
    secondary: '#38bdf8',
    softBg: 'rgba(8, 102, 255, 0.11)',
    border: 'rgba(8, 102, 255, 0.28)',
    solidText: '#ffffff',
  },
  minimax: {
    brand: 'minimax',
    color: '#e2167e',
    secondary: '#f97316',
    softBg: 'rgba(226, 22, 126, 0.11)',
    border: 'rgba(226, 22, 126, 0.28)',
    solidText: '#ffffff',
  },
  mistral: {
    brand: 'mistral',
    color: '#ea580c',
    secondary: '#f59e0b',
    softBg: 'rgba(234, 88, 12, 0.11)',
    border: 'rgba(234, 88, 12, 0.28)',
    solidText: '#ffffff',
  },
  nvidia: {
    brand: 'nvidia',
    color: '#65a30d',
    secondary: '#84cc16',
    softBg: 'rgba(101, 163, 13, 0.11)',
    border: 'rgba(101, 163, 13, 0.28)',
    solidText: '#ffffff',
  },
  amazon: {
    brand: 'amazon',
    color: '#d97706',
    secondary: '#f59e0b',
    softBg: 'rgba(217, 119, 6, 0.11)',
    border: 'rgba(217, 119, 6, 0.28)',
    solidText: '#ffffff',
  },
  tencent: {
    brand: 'tencent',
    color: '#0052d9',
    secondary: '#3b82f6',
    softBg: 'rgba(0, 82, 217, 0.11)',
    border: 'rgba(0, 82, 217, 0.28)',
    solidText: '#ffffff',
  },
  xiaomi: {
    brand: 'xiaomi',
    color: '#ff6900',
    secondary: '#fb923c',
    softBg: 'rgba(255, 105, 0, 0.11)',
    border: 'rgba(255, 105, 0, 0.28)',
    solidText: '#ffffff',
  },
  bytedance: {
    brand: 'bytedance',
    color: '#2563eb',
    secondary: '#06b6d4',
    softBg: 'rgba(37, 99, 235, 0.11)',
    border: 'rgba(37, 99, 235, 0.28)',
    solidText: '#ffffff',
  },
  github: {
    brand: 'github',
    color: '#24292f',
    secondary: '#57606a',
    softBg: 'rgba(36, 41, 47, 0.1)',
    border: 'rgba(36, 41, 47, 0.24)',
    solidText: '#ffffff',
  },
  perplexity: {
    brand: 'perplexity',
    color: '#0e7490',
    secondary: '#06b6d4',
    softBg: 'rgba(14, 116, 144, 0.11)',
    border: 'rgba(14, 116, 144, 0.28)',
    solidText: '#ffffff',
  },
  cohere: {
    brand: 'cohere',
    color: '#39594d',
    secondary: '#10b981',
    softBg: 'rgba(57, 89, 77, 0.11)',
    border: 'rgba(57, 89, 77, 0.28)',
    solidText: '#ffffff',
  },
  other: {
    brand: 'other',
    color: '#4f7ef2',
    secondary: '#7b7cff',
    softBg: 'rgba(79, 126, 242, 0.11)',
    border: 'rgba(79, 126, 242, 0.28)',
    solidText: '#ffffff',
  },
};

export function resolveProviderBrand(raw: string | null | undefined): ProviderBrand {
  const provider = (raw || '').toLowerCase();
  if (provider.includes('openai')) return 'openai';
  if (provider.includes('anthropic') || provider.includes('claude')) return 'anthropic';
  if (provider.includes('google')) return 'google';
  if (provider.includes('gemini')) return 'gemini';
  if (provider.includes('deepseek')) return 'deepseek';
  if (
    provider === 'zai' ||
    provider.includes('z.ai') ||
    provider.includes('zhipu') ||
    provider.includes('glm') ||
    provider.includes('bigmodel')
  ) {
    return 'zhipu';
  }
  if (
    provider.includes('qwen') ||
    provider.includes('alibaba') ||
    provider.includes('dashscope') ||
    provider.includes('tongyi')
  ) {
    return 'qwen';
  }
  if (provider.includes('moonshot') || provider.includes('kimi')) return 'kimi';
  if (
    provider.includes('xai') ||
    provider.includes('x.ai') ||
    provider.includes('grok') ||
    provider.includes('spacexai')
  ) {
    return 'xai';
  }
  if (provider.includes('meta') || provider.includes('llama')) return 'meta';
  if (provider.includes('minimax')) return 'minimax';
  if (provider.includes('mistral')) return 'mistral';
  if (provider.includes('nvidia') || provider.includes('nemotron')) return 'nvidia';
  if (provider.includes('amazon') || provider.includes('bedrock')) return 'amazon';
  if (provider.includes('tencent') || provider.includes('hunyuan')) return 'tencent';
  if (provider.includes('xiaomi') || provider.includes('mimo')) return 'xiaomi';
  if (
    provider.includes('bytedance') ||
    provider.includes('doubao') ||
    provider.includes('volcengine')
  ) {
    return 'bytedance';
  }
  if (provider.includes('github')) return 'github';
  if (provider.includes('perplexity')) return 'perplexity';
  if (provider.includes('cohere')) return 'cohere';
  return 'other';
}

export function getProviderTheme(raw: string | null | undefined): ProviderBrandTheme {
  return THEMES[resolveProviderBrand(raw)];
}
