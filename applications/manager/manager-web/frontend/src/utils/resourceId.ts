/** 集群资源 ID（instance_*_resource.resource_id）：英文字母、数字、下划线、连字符；留空由服务端生成。 */

export const RESOURCE_ID_MAX_LENGTH = 100;
export const RESOURCE_ID_PATTERN = /^[A-Za-z0-9_-]+$/;

export function sanitizeResourceIdInput(raw: string): string {
  return raw.replace(/[^A-Za-z0-9_-]/g, '').slice(0, RESOURCE_ID_MAX_LENGTH);
}

/** 空字符串视为「未指定、由服务端生成」；非空时须符合格式。 */
export function isValidOptionalResourceId(value: string): boolean {
  const trimmed = value.trim();
  if (!trimmed) return true;
  return (
    trimmed.length <= RESOURCE_ID_MAX_LENGTH && RESOURCE_ID_PATTERN.test(trimmed)
  );
}
