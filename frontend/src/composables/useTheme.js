import { computed, ref } from 'vue'

/**
 * Theme preference: "system" | "light" | "dark".
 *
 * The resolved theme is written to <html data-theme> (our token scope) and the
 * `dark` class (Element Plus convention). index.html applies the same value
 * before the bundle loads so a dark-mode user never sees a light flash.
 */
export const THEME_STORAGE_KEY = 'mock-theme'
export const THEME_MODES = ['system', 'light', 'dark']

const query = typeof window !== 'undefined' && window.matchMedia
  ? window.matchMedia('(prefers-color-scheme: dark)')
  : null

function readStored() {
  try {
    const value = window.localStorage.getItem(THEME_STORAGE_KEY)
    return THEME_MODES.includes(value) ? value : 'system'
  } catch (error) {
    return 'system'
  }
}

const mode = ref(readStored())
const systemDark = ref(query ? query.matches : false)
let initialized = false

const resolved = computed(() => {
  if (mode.value === 'system') return systemDark.value ? 'dark' : 'light'
  return mode.value
})

function apply() {
  if (typeof document === 'undefined') return
  const root = document.documentElement
  root.dataset.theme = resolved.value
  root.classList.toggle('dark', resolved.value === 'dark')
  root.style.colorScheme = resolved.value
  const meta = document.querySelector('meta[name="theme-color"]')
  if (meta) meta.setAttribute('content', resolved.value === 'dark' ? '#11141a' : '#f5f6f8')
}

function onSystemChange(event) {
  systemDark.value = event.matches
  if (mode.value === 'system') apply()
}

function onStorage(event) {
  if (event.key !== THEME_STORAGE_KEY) return
  mode.value = THEME_MODES.includes(event.newValue) ? event.newValue : 'system'
  apply()
}

export function initTheme() {
  if (typeof window === 'undefined') return
  apply()
  if (initialized) return
  initialized = true
  if (query) {
    if (query.addEventListener) query.addEventListener('change', onSystemChange)
    else query.addListener?.(onSystemChange)
  }
  window.addEventListener('storage', onStorage)
}

export function setTheme(next) {
  if (!THEME_MODES.includes(next) || next === mode.value) return
  mode.value = next
  try {
    window.localStorage.setItem(THEME_STORAGE_KEY, next)
  } catch (error) {
    // Private mode / storage disabled: the choice still holds for this session.
  }
  apply()
}

export function useTheme() {
  initTheme()
  return { mode, resolved, systemDark, setTheme }
}