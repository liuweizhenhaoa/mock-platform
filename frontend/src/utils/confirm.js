import { ElMessageBox } from '../element'

/**
 * Promise-safe wrappers around Element Plus message boxes.
 *
 * ElMessageBox rejects with "cancel"/"close" whenever the user dismisses the
 * dialog. Callers only need a boolean (confirm) or null (prompt) result so a
 * dismissed dialog never surfaces as an unhandled rejection.
 */
export async function confirmAction(message, title, options = {}) {
  try {
    await ElMessageBox.confirm(message, title, options)
    return true
  } catch (error) {
    return false
  }
}

export async function promptAction(message, title, options = {}) {
  try {
    const result = await ElMessageBox.prompt(message, title, options)
    return result && result.value !== undefined ? result.value : null
  } catch (error) {
    return null
  }
}
