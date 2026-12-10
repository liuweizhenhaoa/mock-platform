/**
 * Cross-component registry for the active unsaved rule draft.
 *
 * The project/environment switchers live in App.vue while the draft state lives in
 * the HTTP / method rule views. Views register a tiny handle here on mount so the
 * global switcher can ask before it silently changes scope.
 */
const guards = new Set()

export function registerDraftGuard(guard) {
  if (!guard) return () => {}
  guards.add(guard)
  return () => guards.delete(guard)
}

export function findDirtyDraftGuard() {
  for (const guard of guards) {
    try {
      if (guard.isDirty?.()) return guard
    } catch (error) {
      // A broken guard must never block scope switching.
    }
  }
  return null
}

export function clearDraftGuardsForTests() {
  guards.clear()
}
