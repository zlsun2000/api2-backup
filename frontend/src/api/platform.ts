export interface PlatformInfo {
  name: string
  shortName: string
  slogan: string
  version: string
}

export interface CurrentUser {
  account: string
  displayName: string
  role: string
  avatarText: string
}

async function getJson<T>(url: string): Promise<T> {
  const response = await fetch(url, {
    headers: { Accept: 'application/json' },
  })
  if (!response.ok) {
    throw new Error(`请求失败：${response.status} ${url}`)
  }
  return (await response.json()) as T
}

export function fetchPlatformInfo(): Promise<PlatformInfo> {
  return getJson<PlatformInfo>('/api/platform/info')
}

export function fetchCurrentUser(): Promise<CurrentUser> {
  return getJson<CurrentUser>('/api/auth/me')
}
