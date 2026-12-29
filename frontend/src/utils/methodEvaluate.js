/**
 * 方法规则「试推演」面板的纯逻辑：打开弹窗时如何替用户填一份大概率有意义的示例参数。
 * 比对语义与后端 MethodEvaluationService.argFailure 完全一致：
 * EQUALS 拿整段参数文本精确比对，CONTAINS 在整段文本里找子串，REGEX 在整段文本上 find。
 * 因此示例参数按匹配类型给出「最可能满足条件」的形状，且始终可编辑——推演答案由服务端
 * 按当前已保存规则给出，预填只是省一次手敲。
 */

export function evaluatePrefill(rule) {
  const matchType = String(rule?.argMatchType || 'NONE').toUpperCase()
  const expected = rule?.argMatchValue == null ? '' : String(rule.argMatchValue)
  if ((matchType === 'EQUALS' || matchType === 'CONTAINS') && expected.trim() !== '') {
    // EQUALS 比对的是整段参数文本：示例直接用期望值本身；CONTAINS 用 JSON 数组包裹即可命中。
    return {
      args: matchType === 'EQUALS' ? expected : JSON.stringify([expected]),
      hint: matchType === 'EQUALS'
        ? '示例即该规则的 EQUALS 期望值本身（参数按整段文本精确比对），可改成真实调用形态'
        : '示例参数包含该规则的 CONTAINS 期望值，可改成真实调用形态'
    }
  }
  if (matchType === 'REGEX' && expected.trim() !== '') {
    return {
      args: JSON.stringify([expected]),
      hint: '正则比对作用于整段参数文本，示例不保证命中，请按真实调用参数修改'
    }
  }
  return { args: '[]', hint: '探针上报的参数是 JSON 数组文本，可改成真实调用参数' }
}

/** 弹窗里的环境下拉：规则所属环境排首位，其余按平台列表顺序。 */
export function evaluateEnvironmentOrder(environments, preferredCode) {
  const list = Array.isArray(environments) ? environments.filter((env) => env && env.code) : []
  if (!preferredCode) return list
  const preferred = list.filter((env) => env.code === preferredCode)
  return [...preferred, ...list.filter((env) => env.code !== preferredCode)]
}
