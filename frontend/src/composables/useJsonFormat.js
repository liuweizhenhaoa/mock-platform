import { ElMessage } from '../element'
import { formatJsonText } from '../utils/jsonFormat'

/**
 * Wires a JSON textarea with automatic formatting on blur/paste and an explicit format action.
 *
 * Auto-formatting only runs when the editor loses focus or content is pasted, never while the
 * user is typing, so the caret is not moved mid-keystroke. Invalid or non-object JSON is left
 * untouched; the explicit action explains why with a non-blocking toast instead of a dialog.
 */
export function useJsonFormat() {
  function autoFormat(get, set) {
    const result = formatJsonText(get())
    if (result.changed) set(result.text)
    return result
  }

  function formatNow(get, set, label = 'JSON') {
    const result = formatJsonText(get())
    if (result.reason === 'empty') {
      ElMessage.info(`${label}为空，无需格式化`)
    } else if (result.reason === 'template') {
      ElMessage.info(`${label}包含模板变量，已保持原样`)
    } else if (result.reason === 'invalid') {
      ElMessage.warning(`${label}不是合法 JSON，已保持原样`)
    } else if (result.reason === 'scalar') {
      ElMessage.info(`${label}不是对象或数组，已保持原样`)
    } else if (result.changed) {
      set(result.text)
      ElMessage.success(`${label}已格式化`)
    } else {
      ElMessage.info(`${label}已是格式化结果`)
    }
    return result
  }

  /** Returns the blur/paste handlers plus the button action for one field. */
  function bind(get, set, label, enabled = () => true) {
    return {
      onBlur: () => {
        if (enabled()) autoFormat(get, set)
      },
      onPaste: () => {
        if (!enabled()) return
        setTimeout(() => autoFormat(get, set), 0)
      },
      format: () => formatNow(get, set, label)
    }
  }

  return { autoFormat, formatNow, bind }
}
