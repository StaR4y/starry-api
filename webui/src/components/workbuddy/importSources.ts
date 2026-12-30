/**
 * 导入账号的来源：一个或多个 .json 文件、WorkBuddy Manager「导出账号」得到的 accounts.zip，或者粘贴的 JSON。
 * 这里只做纯逻辑（读文件、解压、拆出账号、去重、分批、逐批发送并把结果对回来源），不碰界面，也不存任何东西。
 *
 * 账号凭证只在内存里：读出来的内容交给调用方，导入成功后由调用方丢掉；这里从不回显、记录令牌，
 * 报给人看的原因（problem / skipped 的 reason）都是固定的文字或插件写的说明，不带内容的任何片段。
 *
 * 为什么在浏览器里解压：宿主对一次面板命令的入参有 64 KiB 的上限，压缩包放不进去；而插件只需要账号的 JSON。
 * 解压只用浏览器自带的 DecompressionStream，不引入任何依赖；数量、大小都有上限，防止一个恶意的压缩包把页面撑死。
 */
import { t } from '@/i18n';
import type { RpcResult, WorkBuddyImportResult, WorkBuddySite } from '@/api/workbuddy';
import {
  cleanImportText,
  expandAccountEntries,
  failureText,
  hasAmbiguousWrapper,
  normalizeImportResult,
} from './workbuddyMeta';

/** 单个 .json（或压缩包里的一个 .json）最大 2 MiB，和 WorkBuddy Manager 的上传限制一样 */
export const IMPORT_FILE_MAX_BYTES = 2 * 1024 * 1024;
/** 压缩包本身最大 32 MiB；解压出来的 .json 加起来也不超过这个数 */
export const IMPORT_ZIP_MAX_BYTES = 32 * 1024 * 1024;
/** 压缩包的目录里最多认这么多条（含文件夹和别的文件） */
export const IMPORT_ZIP_MAX_ENTRIES = 5000;
/** 一次最多选这么多个文件 */
export const IMPORT_MAX_FILES = 500;
/** 一轮导入最多发这么多个账号；多出来的留在原处，导完这一轮再点一次导入 */
export const IMPORT_MAX_ACCOUNTS = 1000;
/** 每批最多这么多个账号：一批里的账号要逐个登记到宿主，批小一点响应快、出了问题也只影响一小批 */
export const IMPORT_BATCH_ACCOUNTS = 20;
/**
 * 每批发给宿主的入参（整个 {text, site} 序列化之后）不超过这个数，字符数和 UTF-8 字节数都按它算：宿主两样都量，
 * 上限都是 64 KiB（65536），这里留余量。插件另外按文本的字节数卡 64 KiB，而文本比整个入参短，所以这一条也管住了它。
 */
export const IMPORT_BATCH_LIMIT = 60_000;

/** 一个待导入的账号 */
export interface ImportEntry {
  /** 来自哪里：文件名、「压缩包 / 里面的文件名」，或「粘贴的内容」 */
  source: string;
  /** 在那份内容里排第几个，从 0 开始 */
  position: number;
  /** 那份内容里一共有几个账号（只有一个时不必写「第几项」） */
  count: number;
  value: Record<string, unknown>;
}

/** 导入之前就知道不行的来源或条目 */
export interface ImportProblem {
  source: string;
  /** 整份内容的问题（文件读不出来、不是 JSON）没有位置 */
  position: number | null;
  count: number;
  reason: string;
}

export interface ImportPlan {
  entries: ImportEntry[];
  problems: ImportProblem[];
}

/** 能读出内容的文件：浏览器的 File，或测试里的替身 */
export interface PickedFile {
  name: string;
  size: number;
  arrayBuffer(): Promise<ArrayBuffer>;
}

/** 读取失败，message 已经是可以直接给人看的文字 */
class ImportReadError extends Error {}

export function emptyPlan(): ImportPlan {
  return { entries: [], problems: [] };
}

export function mergePlans(plans: ImportPlan[]): ImportPlan {
  return {
    entries: plans.flatMap((plan) => plan.entries),
    problems: plans.flatMap((plan) => plan.problems),
  };
}

function problemPlan(source: string, position: number | null, reason: string, count = 1): ImportPlan {
  return { entries: [], problems: [{ source, position, count, reason }] };
}

/** 给人看的来源：只有一项的内容就是它的名字，多项的写上第几项 */
export function sourceLabel(item: { source: string; position: number | null; count: number }): string {
  if (item.position === null || item.count <= 1) return item.source;
  return `${item.source} · ${t('第 {p0} 项', { p0: item.position + 1 })}`;
}

/** 显示时会骗人或看不见的字符：控制字符（含 C1）、零宽字符、换行分隔符、方向控制符、BOM */
function isHiddenChar(code: number): boolean {
  return (
    code < 0x20 ||
    (code >= 0x7f && code <= 0x9f) ||
    (code >= 0x200b && code <= 0x200f) ||
    (code >= 0x2028 && code <= 0x202e) ||
    (code >= 0x2066 && code <= 0x2069) ||
    code === 0xfeff
  );
}

/** 文件名只用来显示：看不见或会骗人的字符换成空格、限长 */
function displayName(raw: string): string {
  let cleaned = '';
  for (const char of raw) {
    cleaned += isHiddenChar(char.codePointAt(0) ?? 0) ? ' ' : char;
  }
  cleaned = cleaned.trim();
  return cleaned.length > 120 ? `${cleaned.slice(0, 117)}...` : cleaned;
}

/** 文件列表和结果里显示的文件名（页面上显示文件名一律用它，不用浏览器给的原始名字） */
export function fileLabel(raw: string): string {
  return displayName(raw) || t('未命名文件');
}

/* ---------- 一份文本里的账号 ---------- */

const DEVICE_TOKEN_KEYS = ['device_token', 'deviceToken'];

function plainObject(value: unknown): value is Record<string, unknown> {
  return !!value && typeof value === 'object' && !Array.isArray(value);
}

function copyWithout(holder: Record<string, unknown>): Record<string, unknown> {
  const rest = { ...holder };
  for (const key of DEVICE_TOKEN_KEYS) delete rest[key];
  return rest;
}

/**
 * WorkBuddy Manager 的账号文件里有一个顶层的设备标识（device_token）。插件不用它、也不存它，
 * 所以在这里就去掉（顶层，以及 auth / account 里同名的），不让它跟着账号一起发出页面
 * （别的多余字段 proxy / weight / credits 不是凭证，留给插件忽略）。
 */
function withoutDeviceToken(value: Record<string, unknown>): Record<string, unknown> {
  let result = value;
  if (DEVICE_TOKEN_KEYS.some((key) => key in result)) result = copyWithout(result);
  for (const name of ['auth', 'account']) {
    const inner = result[name];
    if (plainObject(inner) && DEVICE_TOKEN_KEYS.some((key) => key in inner)) {
      result = { ...result, [name]: copyWithout(inner) };
    }
  }
  return result;
}

/**
 * 把一份 JSON 文本拆成账号。认三种写法：一个账号对象、对象数组、WorkBuddy Manager 导入时也认的 {"accounts":[…]}。
 * 不是对象的项只跳过它自己，其余的照常导入（和 Manager 一样：坏条目不拖累好条目）；
 * accounts 外壳同时带着账号自己的字段（令牌、uid……），分不清是哪一个，整份不导入（插件也这样）。
 */
export function planFromText(source: string, raw: string): ImportPlan {
  const body = cleanImportText(raw);
  if (!body) return problemPlan(source, null, t('内容是空的'));
  let parsed: unknown;
  try {
    parsed = JSON.parse(body);
  } catch {
    return problemPlan(source, null, t('文件格式无效'));
  }
  if (hasAmbiguousWrapper(parsed)) {
    return problemPlan(source, null, t('里面既有 accounts 列表，又有账号自己的字段，分不清是哪一个，请拆开'));
  }
  const items = expandAccountEntries(parsed);
  if (items.length === 0) return problemPlan(source, null, t('里面没有账号'));
  const plan = emptyPlan();
  items.forEach((item, position) => {
    if (item && typeof item === 'object' && !Array.isArray(item)) {
      plan.entries.push({
        source,
        position,
        count: items.length,
        value: withoutDeviceToken(item as Record<string, unknown>),
      });
    } else {
      plan.problems.push({ source, position, count: items.length, reason: t('这一项不是对象') });
    }
  });
  return plan;
}

/**
 * 这份内容是不是 WorkBuddy 的账号文件：WorkBuddy Manager 导出的那种，每个账号是
 * {"account":{…},"auth":{"accessToken","refreshToken",…}}，可以是一个对象、对象数组，或 {"accounts":[…]}。
 * 只认 WorkBuddy 特有的写法——令牌放在 auth 里，并且带着 account 或 auth.realm / auth.domain；
 * 令牌直接写在最外层的写法（Kiro、Codex 的文件也是那样）分不出是谁的，不在这里认，免得把别家的令牌当成 WorkBuddy 的发出去。
 * 批量导入对话框靠它在「账号 JSON」里认出 WorkBuddy 的文件，转去 WorkBuddy 导入。
 */
export function looksLikeWorkBuddyAccounts(parsed: unknown): boolean {
  const items = expandAccountEntries(parsed);
  return items.length > 0 && items.every(isManagerAccount);
}

/** 插件读账号身份用的几个键（uid / uin / userId / user_id），在 auth 里或最外层都可能 */
const IDENTITY_KEYS = ['uid', 'uin', 'userId', 'user_id'];

function isManagerAccount(value: unknown): boolean {
  if (!plainObject(value)) return false;
  const auth = value.auth;
  if (!plainObject(auth)) return false;
  const token = auth.accessToken ?? auth.access_token;
  if (typeof token !== 'string' || token.trim() === '') return false;
  return (
    plainObject(value.account) ||
    typeof auth.realm === 'string' ||
    typeof auth.domain === 'string' ||
    IDENTITY_KEYS.some((key) => key in value || key in auth)
  );
}

/** 文件名是 WorkBuddy Manager 才会产生的：导出的压缩包、停用账号的 .json.disabled（通用的账号导入不认它们） */
export function isManagerFileName(name: string): boolean {
  return /\.(zip|json\.disabled)$/i.test(name);
}

/* ---------- 文件 ---------- */

function decodeUtf8(bytes: Uint8Array): string {
  return new TextDecoder('utf-8').decode(bytes);
}

function isAccountJsonName(name: string): boolean {
  const lower = name.toLowerCase();
  return lower.endsWith('.json') || lower.endsWith('.json.disabled');
}

/**
 * 读一个选中的文件：.json（含 Manager 目录里的 .json.disabled）或 accounts.zip。
 * 读不了就只在结果里记一条原因，不抛错——一个坏文件不能影响同时选的其它文件。
 */
export async function planFromFile(file: PickedFile): Promise<ImportPlan> {
  const name = fileLabel(file.name);
  try {
    if (name.toLowerCase().endsWith('.zip')) return await planFromZip(name, file);
    if (!isAccountJsonName(name)) {
      return problemPlan(name, null, t('只支持 .json 文件，或 WorkBuddy Manager 导出的 .zip 包'));
    }
    if (file.size > IMPORT_FILE_MAX_BYTES) return problemPlan(name, null, t('文件不能超过 2 MB'));
    const bytes = new Uint8Array(await file.arrayBuffer());
    // 声称的大小不可信，读到的才算
    if (bytes.length > IMPORT_FILE_MAX_BYTES) return problemPlan(name, null, t('文件不能超过 2 MB'));
    return planFromText(name, decodeUtf8(bytes));
  } catch (error) {
    return problemPlan(
      name,
      null,
      error instanceof ImportReadError ? error.message : t('读取文件失败'),
    );
  }
}

async function planFromZip(zipName: string, file: PickedFile): Promise<ImportPlan> {
  if (file.size > IMPORT_ZIP_MAX_BYTES) return problemPlan(zipName, null, t('压缩包不能超过 32 MB'));
  const bytes = new Uint8Array(await file.arrayBuffer());
  if (bytes.length > IMPORT_ZIP_MAX_BYTES) return problemPlan(zipName, null, t('压缩包不能超过 32 MB'));
  const files = await readZipJsonFiles(bytes);
  if (files.length === 0) return problemPlan(zipName, null, t('压缩包里没有 .json 文件'));
  return mergePlans(
    files.map((item) => {
      const source = `${zipName} / ${item.name}`;
      return item.data ? planFromText(source, decodeUtf8(item.data)) : problemPlan(source, null, item.error ?? '');
    }),
  );
}

/* ---------- zip ---------- */

export interface ZipJsonFile {
  name: string;
  /** 解压出来的内容；这个条目读不了时没有，原因在 error */
  data?: Uint8Array;
  error?: string;
}

const EOCD_SIGNATURE = 0x06054b50;
const CENTRAL_SIGNATURE = 0x02014b50;
const LOCAL_SIGNATURE = 0x04034b50;
const EOCD_MIN = 22;
const MAX_COMMENT = 0xffff;

/**
 * 读 zip 里的 .json / .json.disabled 条目（目录、__MACOSX、点开头的文件、别的类型一律忽略）。
 * 只认存储和 deflate 两种压缩方式，不认加密和 ZIP64；大小以压缩包目录里写的为准，解压时一旦超过目录里写的大小就立刻停
 * （目录里写的大小可以是假的，一个条目也不能让页面白白解压几兆；所有条目声称的大小加起来不超过 32 MiB，所以总共的解压量也不会超）。
 * 压缩包本身不对（找不到目录、条目太多、解压后太大、浏览器不能解压）抛 {@link ImportReadError}；单个条目的问题只记在那个条目上。
 */
export async function readZipJsonFiles(bytes: Uint8Array): Promise<ZipJsonFile[]> {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  try {
    return await readZipEntries(bytes, view);
  } catch (error) {
    if (error instanceof ImportReadError) throw error;
    // DataView 越界、解压流出错：压缩包是坏的
    throw new ImportReadError(t('不是有效的 zip 文件'));
  }
}

async function readZipEntries(bytes: Uint8Array, view: DataView): Promise<ZipJsonFile[]> {
  const eocd = findEndOfCentralDirectory(view);
  const total = view.getUint16(eocd + 10, true);
  const directorySize = view.getUint32(eocd + 12, true);
  const directoryOffset = view.getUint32(eocd + 16, true);
  if (total === 0xffff || directorySize === 0xffffffff || directoryOffset === 0xffffffff) {
    throw new ImportReadError(t('不支持 ZIP64 的压缩包'));
  }
  if (total > IMPORT_ZIP_MAX_ENTRIES) throw new ImportReadError(t('压缩包里的文件太多'));
  if (directoryOffset + directorySize > eocd) throw new ImportReadError(t('不是有效的 zip 文件'));

  const decoder = new TextDecoder('utf-8');
  const found: ZipJsonFile[] = [];
  let cursor = directoryOffset;
  let declaredTotal = 0;
  for (let index = 0; index < total; index += 1) {
    if (cursor + 46 > directoryOffset + directorySize || view.getUint32(cursor, true) !== CENTRAL_SIGNATURE) {
      throw new ImportReadError(t('不是有效的 zip 文件'));
    }
    const flags = view.getUint16(cursor + 8, true);
    const method = view.getUint16(cursor + 10, true);
    const compressedSize = view.getUint32(cursor + 20, true);
    const size = view.getUint32(cursor + 24, true);
    const nameLength = view.getUint16(cursor + 28, true);
    const extraLength = view.getUint16(cursor + 30, true);
    const commentLength = view.getUint16(cursor + 32, true);
    const localOffset = view.getUint32(cursor + 42, true);
    const next = cursor + 46 + nameLength + extraLength + commentLength;
    if (next > directoryOffset + directorySize) throw new ImportReadError(t('不是有效的 zip 文件'));
    const rawName = decoder.decode(bytes.subarray(cursor + 46, cursor + 46 + nameLength));
    cursor = next;

    if (!wantedZipName(rawName)) continue;
    const name = displayName(rawName);
    const file: ZipJsonFile = { name };
    found.push(file);
    const zip64 = size === 0xffffffff || compressedSize === 0xffffffff || localOffset === 0xffffffff;
    if (!zip64) declaredTotal += size;
    if (declaredTotal > IMPORT_ZIP_MAX_BYTES) throw new ImportReadError(t('解压后的内容太大'));
    if (zip64) {
      file.error = t('不支持 ZIP64 的压缩包');
    } else if ((flags & 0x1) !== 0) {
      file.error = t('加密的条目不能读取');
    } else if (method !== 0 && method !== 8) {
      file.error = t('不支持的压缩方式');
    } else if (size > IMPORT_FILE_MAX_BYTES) {
      file.error = t('文件不能超过 2 MB');
    } else {
      try {
        file.data = await extractZipEntry(bytes, view, { method, compressedSize, size, localOffset, limit: directoryOffset });
      } catch (error) {
        file.error = error instanceof ImportReadError ? error.message : t('压缩包里的这个文件损坏了');
      }
    }
  }
  return found;
}

/** 目录结束记录在文件末尾，后面最多跟 64 KiB 的注释；从后往前找 */
function findEndOfCentralDirectory(view: DataView): number {
  const last = view.byteLength - EOCD_MIN;
  const first = Math.max(0, last - MAX_COMMENT);
  for (let at = last; at >= first; at -= 1) {
    if (view.getUint32(at, true) === EOCD_SIGNATURE) return at;
  }
  throw new ImportReadError(t('不是有效的 zip 文件'));
}

/** 要读的条目：.json / .json.disabled，不在 __MACOSX 里，文件名不以点开头 */
function wantedZipName(rawName: string): boolean {
  const normalized = rawName.replace(/\\/g, '/');
  if (normalized.endsWith('/')) return false;
  const parts = normalized.split('/');
  if (parts.includes('__MACOSX')) return false;
  const base = parts[parts.length - 1] ?? '';
  return !base.startsWith('.') && isAccountJsonName(base);
}

interface ZipEntryHeader {
  method: number;
  compressedSize: number;
  size: number;
  localOffset: number;
  /** 条目的数据必须在这个位置之前结束（压缩包的目录从这里开始） */
  limit: number;
}

async function extractZipEntry(bytes: Uint8Array, view: DataView, entry: ZipEntryHeader): Promise<Uint8Array> {
  const at = entry.localOffset;
  if (at + 30 > entry.limit || view.getUint32(at, true) !== LOCAL_SIGNATURE) {
    throw new ImportReadError(t('压缩包里的这个文件损坏了'));
  }
  const start = at + 30 + view.getUint16(at + 26, true) + view.getUint16(at + 28, true);
  const end = start + entry.compressedSize;
  if (end > entry.limit) throw new ImportReadError(t('压缩包里的这个文件损坏了'));
  const stored = bytes.subarray(start, end);
  // 解压到目录里写的大小为止：多出来一个字节就停，不管它声称自己有多大
  const data = entry.method === 0 ? stored : await inflateRaw(stored, entry.size);
  // 目录里写的原始大小要对得上：对不上说明压缩包被动过手脚或者损坏了
  if (data.length !== entry.size) throw new ImportReadError(t('压缩包里的这个文件损坏了'));
  return data;
}

/** deflate 解压，最多读 maxBytes 字节（调用方给的是目录里写的原始大小）：超了立刻停，不让一个条目白白解压几兆 */
async function inflateRaw(data: Uint8Array, maxBytes: number): Promise<Uint8Array> {
  if (typeof DecompressionStream === 'undefined') {
    throw new ImportReadError(t('这个浏览器不能解压 zip，请先解压，再选里面的 .json 文件'));
  }
  const source = new ReadableStream<Uint8Array>({
    start(controller) {
      controller.enqueue(data);
      controller.close();
    },
  });
  const reader = source.pipeThrough(new DecompressionStream('deflate-raw')).getReader();
  const chunks: Uint8Array[] = [];
  let length = 0;
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      length += value.length;
      if (length > maxBytes) {
        await reader.cancel();
        throw new ImportReadError(t('压缩包里的这个文件损坏了'));
      }
      chunks.push(value);
    }
  } catch (error) {
    if (error instanceof ImportReadError) throw error;
    throw new ImportReadError(t('压缩包里的这个文件损坏了'));
  }
  const out = new Uint8Array(length);
  let offset = 0;
  for (const chunk of chunks) {
    out.set(chunk, offset);
    offset += chunk.length;
  }
  return out;
}

/* ---------- 去重与数量上限 ---------- */

const UID_KEYS = ['uid', 'uin', 'userId', 'user_id'];

function textAt(holder: unknown, key: string): string {
  if (!holder || typeof holder !== 'object') return '';
  const value = (holder as Record<string, unknown>)[key];
  return typeof value === 'string' ? value.trim() : '';
}

/** 条目自己写的 uid（和插件找 uid 的顺序一样：account、顶层、auth）；没写或写得不是文本就是空串 */
export function entryUid(value: Record<string, unknown>): string {
  for (const holder of [value.account, value, value.auth]) {
    for (const key of UID_KEYS) {
      const uid = textAt(holder, key);
      if (uid) return uid;
    }
  }
  return '';
}

/**
 * 同一个 uid 只留第一个，其余记成问题。插件在同一批里也会做同样的事，这里是为了跨批、跨文件也一致
 * （否则同一个账号出现在两个文件里，会变成「导入了又更新了」）。
 */
export function dedupeEntries(plan: ImportPlan): ImportPlan {
  const seen = new Set<string>();
  const result = emptyPlan();
  result.problems.push(...plan.problems);
  for (const entry of plan.entries) {
    const uid = entryUid(entry.value);
    if (uid && seen.has(uid)) {
      result.problems.push({
        source: entry.source,
        position: entry.position,
        count: entry.count,
        reason: t('和前面的账号是同一个（uid 相同）'),
      });
      continue;
    }
    if (uid) seen.add(uid);
    result.entries.push(entry);
  }
  return result;
}

/** 一轮导入最多发 max 个账号，多出来的不是丢掉，留到下一轮 */
export function splitForRun(
  entries: ImportEntry[],
  max = IMPORT_MAX_ACCOUNTS,
): { now: ImportEntry[]; later: ImportEntry[] } {
  return { now: entries.slice(0, max), later: entries.slice(max) };
}

/**
 * 一轮导入之后还没处理的账号，导入页把它们留在原处，下一次导入只发这些：留到下一轮的，加上因为某一批失败而没有发出去的。
 * 已经得到回答的（导入了、被插件跳过了）和单个就太大没发的（已经报告过了）都不留——否则重试会把导入过的账号再发一遍。
 */
export function unsentAfter(
  split: { now: ImportEntry[]; later: ImportEntry[] },
  batchPlan: BatchPlan,
  run: ImportRun,
): ImportEntry[] {
  const done = new Set<ImportEntry>([...run.answered, ...batchPlan.dropped]);
  return [...split.now.filter((entry) => !done.has(entry)), ...split.later];
}

/* ---------- 分批 ---------- */

/** 一批要发给插件的文本：账号对象组成的数组 */
export function batchText(batch: ImportEntry[]): string {
  return JSON.stringify(batch.map((entry) => entry.value));
}

function utf8Length(text: string): number {
  return new TextEncoder().encode(text).length;
}

/**
 * 这一批发出去时宿主看到的入参（整个 {text, site} 序列化之后）有多长：字符数和 UTF-8 字节数宿主都量，
 * 引号、反斜杠在入参里会再转义一层，中文一个字符占三个字节，所以两样都要按整个入参算，不能只量文本。
 */
function batchWeight(batch: ImportEntry[], site?: string): { chars: number; bytes: number } {
  const text = batchText(batch);
  const wire = JSON.stringify(site ? { text, site } : { text });
  return { chars: wire.length, bytes: utf8Length(wire) };
}

function fits(batch: ImportEntry[], site?: string): boolean {
  const weight = batchWeight(batch, site);
  return weight.chars <= IMPORT_BATCH_LIMIT && weight.bytes <= IMPORT_BATCH_LIMIT;
}

export interface BatchPlan {
  batches: ImportEntry[][];
  /** 单个账号就放不进一批（凭证大得不正常）：不发 */
  oversize: ImportProblem[];
  /** 上面那些账号本身（导入页据此知道哪些是已经处理过的，不必留下来） */
  dropped: ImportEntry[];
}

/** 按顺序把账号装进批：每批最多 IMPORT_BATCH_ACCOUNTS 个，序列化之后不超过 IMPORT_BATCH_LIMIT */
export function planBatches(entries: ImportEntry[], site?: string): BatchPlan {
  const plan: BatchPlan = { batches: [], oversize: [], dropped: [] };
  let current: ImportEntry[] = [];
  for (const entry of entries) {
    if (!fits([entry], site)) {
      plan.dropped.push(entry);
      plan.oversize.push({
        source: entry.source,
        position: entry.position,
        count: entry.count,
        reason: t('这一项太大，没有发送'),
      });
      continue;
    }
    if (current.length >= IMPORT_BATCH_ACCOUNTS || !fits([...current, entry], site)) {
      plan.batches.push(current);
      current = [];
    }
    current.push(entry);
  }
  if (current.length > 0) plan.batches.push(current);
  return plan;
}

/* ---------- 逐批发送 ---------- */

export interface ImportSkip {
  label: string;
  reason: string;
}

export interface ImportRun {
  imported: WorkBuddyImportResult['imported'];
  /** 插件跳过的账号，已经对回了来源 */
  skipped: ImportSkip[];
  /** 某一批被拒绝或没发出去时的说明；空表示每一批都得到了回答 */
  failure: string;
  /** 因为前面的批失败而没有发出去的账号数 */
  notSent: number;
  /** 得到了插件回答的账号（导入了的，和被插件跳过的），导入页据此把它们从待导入里拿掉 */
  answered: ImportEntry[];
}

export type ImportSender = (
  text: string,
  site?: WorkBuddySite,
) => Promise<RpcResult<WorkBuddyImportResult>>;

function countFrom(batches: ImportEntry[][], from: number): number {
  let n = 0;
  for (let i = from; i < batches.length; i += 1) n += batches[i].length;
  return n;
}

/**
 * 一批一批发给插件。某一批整个失败（插件报告 ok:false，或请求没发出去）就停下，已经导入的保留，
 * 没发的数目记在 notSent，调用方可以让人重试。插件跳过的账号按它在这一批里的位置对回来源。
 */
export async function runImport(
  batches: ImportEntry[][],
  send: ImportSender,
  site: WorkBuddySite | undefined,
  onProgress?: (done: number, total: number) => void,
): Promise<ImportRun> {
  const run: ImportRun = { imported: [], skipped: [], failure: '', notSent: 0, answered: [] };
  const total = countFrom(batches, 0);
  let done = 0;
  onProgress?.(done, total);
  for (let index = 0; index < batches.length; index += 1) {
    const batch = batches[index];
    let reply: RpcResult<WorkBuddyImportResult>;
    try {
      reply = await send(batchText(batch), site);
    } catch {
      run.failure = t('没能联系上插件，剩下的没有发送');
      run.notSent = countFrom(batches, index);
      break;
    }
    if (reply.ok === false) {
      run.failure = failureText(reply);
      run.notSent = countFrom(batches, index);
      break;
    }
    const result = normalizeImportResult(reply);
    run.imported.push(...result.imported);
    for (const skip of result.skipped) {
      const entry = skip.index >= 0 ? batch[skip.index] : undefined;
      run.skipped.push({ label: entry ? sourceLabel(entry) : t('其中一项'), reason: skip.reason });
    }
    run.answered.push(...batch);
    done += batch.length;
    onProgress?.(done, total);
  }
  return run;
}
