const scriptPromises = new Map<string, Promise<void>>()
const stylePromises = new Map<string, Promise<void>>()

/** 追加外部脚本，并保证同一 URL 只加载一次；加载失败时允许下次重试。 */
export function loadScriptOnce(
  src: string,
  attributes: Record<string, string> = {},
): Promise<void> {
  const cached = scriptPromises.get(src)
  if (cached) {
    return cached
  }

  const promise = new Promise<void>((resolve, reject) => {
    const existing = Array.from(document.scripts).find((script) => script.src === src)
    if (existing) {
      if (existing.dataset.loaded === 'true') {
        resolve()
        return
      }
      existing.addEventListener('load', () => resolve(), { once: true })
      existing.addEventListener('error', () => reject(new Error(`脚本加载失败：${src}`)), {
        once: true,
      })
      return
    }

    const script = document.createElement('script')
    script.src = src
    script.async = false
    for (const [name, value] of Object.entries(attributes)) {
      script.setAttribute(name, value)
    }
    script.addEventListener(
      'load',
      () => {
        script.dataset.loaded = 'true'
        resolve()
      },
      { once: true },
    )
    script.addEventListener(
      'error',
      () => reject(new Error(`脚本加载失败：${src}`)),
      { once: true },
    )
    document.head.appendChild(script)
  }).catch((error) => {
    scriptPromises.delete(src)
    throw error
  })

  scriptPromises.set(src, promise)
  return promise
}

/** 追加外部样式，并保证同一 URL 只加载一次。 */
export function loadStyleOnce(href: string): Promise<void> {
  const cached = stylePromises.get(href)
  if (cached) {
    return cached
  }

  const promise = new Promise<void>((resolve, reject) => {
    const existing = Array.from(document.querySelectorAll<HTMLLinkElement>('link[rel="stylesheet"]'))
      .find((link) => link.href === href)
    if (existing) {
      resolve()
      return
    }

    const link = document.createElement('link')
    link.rel = 'stylesheet'
    link.href = href
    link.addEventListener('load', () => resolve(), { once: true })
    link.addEventListener('error', () => reject(new Error(`样式加载失败：${href}`)), {
      once: true,
    })
    document.head.appendChild(link)
  }).catch((error) => {
    stylePromises.delete(href)
    throw error
  })

  stylePromises.set(href, promise)
  return promise
}

/** 等待全局对象出现。 */
export async function waitForGlobal<T>(
  getter: () => T | undefined,
  timeoutMs: number,
  label: string,
): Promise<T> {
  const startedAt = Date.now()
  while (Date.now() - startedAt < timeoutMs) {
    const value = getter()
    if (value) {
      return value
    }
    await new Promise((resolve) => window.setTimeout(resolve, 120))
  }
  throw new Error(`${label} 加载超时`)
}
