/** MySQL / SQLAlchemy ``integer`` column range (signed INT32). */
export const INT32_MIN = -2_147_483_648;
export const INT32_MAX = 2_147_483_647;

/**
 * 工作区配额字节数上限，与后端 ``QUOTA_MAX_BYTES`` 对齐。
 * 取 JS Number 安全整数上限（2^53-1，约 8 PiB）；超过后「数值 × 单位」会丢精度，
 * JSON 还可能输出 ``1e+21`` 形式，导致后端 Pydantic int 解析 422。
 */
export const QUOTA_MAX_BYTES = Number.MAX_SAFE_INTEGER;

export function isInt32(value: number): boolean {
  return Number.isInteger(value) && value >= INT32_MIN && value <= INT32_MAX;
}

export function isNonNegInt32(value: number): boolean {
  return Number.isInteger(value) && value >= 0 && value <= INT32_MAX;
}

/** 配额字节数是否在安全范围；``allowUnlimited`` 用于 -1 无限制哨兵。 */
export function isQuotaBytes(value: number, allowUnlimited = false): boolean {
  if (!Number.isSafeInteger(value)) return false;
  if (allowUnlimited && value === -1) return true;
  return value >= 0 && value <= QUOTA_MAX_BYTES;
}
