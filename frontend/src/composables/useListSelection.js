import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'

/**
 * Keeps a master-detail selection in the URL and provides the list keyboard
 * contract used across the app: Up/Down move the selection, Esc clears it.
 *
 * The URL is the source of truth on reload/back; the ref mirrors it so pages
 * can render the selected row immediately.
 */
export function useListSelection({
  items,
  getId,
  param = 'id',
  fallback = true,
  onSelect,
  onClear,
  clearQueryKeys = []
}) {
  const route = useRoute()
  const router = useRouter()
  const selectedId = ref(null)
  let syncing = false
  let dismissed = false

  const list = computed(() => items.value || [])
  // Pages can make fallback conditional (e.g. only after the list tab is active).
  const fallbackEnabled = computed(() =>
    typeof fallback === 'function' ? Boolean(fallback()) : Boolean(fallback)
  )
  const selected = computed(() => {
    if (selectedId.value === null || selectedId.value === undefined) return null
    return list.value.find((item) => String(getId(item)) === String(selectedId.value)) || null
  })

  function queryFor(value) {
    const query = { ...route.query }
    if (value === null || value === undefined || value === '') delete query[param]
    else query[param] = String(value)
    for (const key of clearQueryKeys) delete query[key]
    return query
  }

  function writeQuery(value, history = 'push') {
    const query = queryFor(value)
    const current = route.query[param]
    const next = value === null || value === undefined ? undefined : String(value)
    const staleRelated = clearQueryKeys.some((key) => route.query[key] !== undefined)
    if ((current ?? undefined) === next && !staleRelated) return
    if (history === 'replace') router.replace({ query })
    else router.push({ query })
  }

  function apply(item, { notify = true } = {}) {
    if (!item) {
      selectedId.value = null
      return
    }
    const id = getId(item)
    if (String(selectedId.value) === String(id)) return
    selectedId.value = id
    if (notify) onSelect?.(item)
  }

  function select(item, { history = 'push', notify = true, write = true } = {}) {
    if (!item) {
      clear({ history })
      return
    }
    dismissed = false
    apply(item, { notify })
    if (write) writeQuery(getId(item), history)
  }

  function clear({ history = 'replace', notify = true, write = true } = {}) {
    selectedId.value = null
    dismissed = true
    if (notify) onClear?.()
    if (write) writeQuery(null, history)
  }

  /** Re-enable automatic first-row selection after an explicit dismissal. */
  function resume() {
    dismissed = false
    sync({ force: true })
  }

  /**
   * Restore the selection from ?param after data loads. If there is no query
   * value, select the first row so the right pane is never an empty mystery.
   */
  function sync({ force = false } = {}) {
    if (syncing) return
    const rows = list.value
    if (!rows.length) return
    if (force) dismissed = false
    syncing = true
    try {
      const raw = route.query[param]
      if (raw !== undefined && raw !== null && raw !== '') {
        const found = rows.find((item) => String(getId(item)) === String(raw))
        if (found) {
          dismissed = false
          apply(found)
          return
        }
      }
      if (fallbackEnabled.value && !dismissed) {
        const first = rows[0]
        apply(first)
        writeQuery(getId(first), 'replace')
      }
    } finally {
      syncing = false
    }
  }

  function move(step, event) {
    if (!list.value.length) return false
    const current = selected.value
    let index = current
      ? list.value.findIndex((item) => String(getId(item)) === String(getId(current)))
      : -1
    index = Math.min(list.value.length - 1, Math.max(0, index + step))
    const next = list.value[index]
    if (!next) return false
    select(next)
    if (event?.currentTarget?.querySelector) {
      const active = event.currentTarget.querySelector('.md-item.is-active')
      active?.focus?.()
    }
    return true
  }

  function isTypingTarget(target) {
    if (!target) return false
    const tag = String(target.tagName || '').toLowerCase()
    return target.isContentEditable
      || tag === 'input'
      || tag === 'textarea'
      || tag === 'select'
  }

  function onKeydown(event) {
    if (event.defaultPrevented || event.metaKey || event.ctrlKey || event.altKey) return
    if (isTypingTarget(event.target)) return
    if (event.key === 'ArrowDown') {
      if (move(1, event)) event.preventDefault()
    } else if (event.key === 'ArrowUp') {
      if (move(-1, event)) event.preventDefault()
    } else if (event.key === 'Escape') {
      if (selectedId.value !== null) {
        clear()
        event.preventDefault()
      }
    }
  }

  watch(
    () => route.query[param],
    (value) => {
      const absent = value === undefined || value === null || value === ''
      if (absent && !fallbackEnabled.value) {
        if (selectedId.value !== null) clear({ write: false })
        return
      }
      sync()
    }
  )
  watch(list, () => sync(), { immediate: true })

  return {
    selectedId,
    selected,
    select,
    clear,
    sync,
    resume,
    onKeydown
  }
}
