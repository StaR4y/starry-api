/**
 * AGPL-3.0, section 13: the console tells every user where the source of the running version is. The address is the
 * operator's runtime setting STARRY_SOURCE_URL, delivered with the public appearance (GET /system/appearance); the
 * default below is only what shows while that call has not answered (or has failed).
 */

export const LICENSE_NAME = 'AGPL-3.0-only';
export const LICENSE_URL = 'https://www.gnu.org/licenses/agpl-3.0.html';
export const DEFAULT_SOURCE_URL = 'https://github.com/StaR4y/starry-api';
/** Written next to the console by the production build (see thirdPartyNotices in vite.config.ts). */
export const THIRD_PARTY_NOTICES_HREF = './THIRD-PARTY-NOTICES.txt';

/** The address to link to: an absolute http(s) URL without credentials, otherwise the upstream project. */
export function resolveSourceUrl(value: string | null | undefined): string {
  const candidate = (value ?? '').trim();
  if (!candidate || /[\s"<>\\]/.test(candidate)) return DEFAULT_SOURCE_URL;
  try {
    const url = new URL(candidate);
    const web = url.protocol === 'https:' || url.protocol === 'http:';
    if (!web || !url.hostname || url.username || url.password) return DEFAULT_SOURCE_URL;
    return candidate;
  } catch {
    return DEFAULT_SOURCE_URL;
  }
}
