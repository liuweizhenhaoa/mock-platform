/**
 * SDK 版本比较与升级提示（纯函数）。
 *
 * 平台只负责声明 latestVersion / minimumVersion；「当前装的是哪个版本」由本地决定
 * （node_modules/mock-frontend-sdk/package.json 或 --sdk-version），比较在这里完成。
 * 平台不可达时返回 unknown，绝不把「查不到」误报成「已是最新」。
 */

const SEMVER_PATTERN = /^v?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$/;

export function parseSemver(version) {
  if (typeof version !== 'string') {
    return null;
  }
  const match = SEMVER_PATTERN.exec(version.trim());
  if (!match) {
    return null;
  }
  return {
    major: Number(match[1]),
    minor: Number(match[2]),
    patch: Number(match[3])
  };
}

/** a < b 返回 -1，a === b 返回 0，a > b 返回 1；任一无法解析返回 null。 */
export function compareSemver(a, b) {
  const left = parseSemver(a);
  const right = parseSemver(b);
  if (!left || !right) {
    return null;
  }
  for (const key of ['major', 'minor', 'patch']) {
    if (left[key] !== right[key]) {
      return left[key] < right[key] ? -1 : 1;
    }
  }
  return 0;
}

export function buildUpgradeCommand(latestVersion) {
  const version = parseSemver(latestVersion) ? String(latestVersion).trim().replace(/^v/, '') : 'latest';
  return `npm i -D mock-frontend-sdk@${version}`;
}

/**
 * @param {string} installed 本地已安装版本（空表示没检测到）
 * @param {{latestVersion?: string, minimumVersion?: string, packageName?: string}} release 平台声明
 * @returns {{status: string, installed: string, latestVersion: string, minimumVersion: string,
 *   upgradeCommand: string, message: string}}
 * status: up-to-date | outdated | unsupported | missing | unknown
 */
export function classifySdkVersion(installed, release = {}) {
  const current = typeof installed === 'string' ? installed.trim().replace(/^v/, '') : '';
  const latest = typeof release.latestVersion === 'string' ? release.latestVersion.trim().replace(/^v/, '') : '';
  const minimum = typeof release.minimumVersion === 'string' ? release.minimumVersion.trim().replace(/^v/, '') : '';
  const upgradeCommand = latest ? buildUpgradeCommand(latest) : '';
  const base = {
    installed: current,
    latestVersion: latest,
    minimumVersion: minimum,
    upgradeCommand
  };

  if (!current) {
    return {
      ...base,
      status: 'missing',
      message: latest
        ? `未检测到已安装的 mock-frontend-sdk（node_modules 里没有，或未传 --sdk-version）。安装：${latest ? `npm i -D mock-frontend-sdk@${latest}` : 'npm i -D mock-frontend-sdk'}`
        : '未检测到已安装的 mock-frontend-sdk（node_modules 里没有，或未传 --sdk-version）'
    };
  }
  if (!parseSemver(current)) {
    return {
      ...base,
      status: 'unknown',
      message: `无法解析当前 SDK 版本 "${current}"（期望 1.2.0 这类三段版本号）`
    };
  }
  if (!parseSemver(latest)) {
    return {
      ...base,
      status: 'unknown',
      message: `平台未提供可比较的 latestVersion（收到 "${release.latestVersion ?? ''}"），跳过升级检查`
    };
  }
  if (minimum && parseSemver(minimum) && compareSemver(current, minimum) === -1) {
    return {
      ...base,
      status: 'unsupported',
      message: `当前 SDK ${current} 低于平台最低支持版本 ${minimum}，请升级到 ${latest}：${upgradeCommand}`
    };
  }
  const order = compareSemver(current, latest);
  if (order === -1) {
    return {
      ...base,
      status: 'outdated',
      message: `当前 SDK ${current}，平台最新 ${latest}，建议升级：${upgradeCommand}`
    };
  }
  return {
    ...base,
    status: 'up-to-date',
    message: `当前 SDK ${current} 已是平台最新版本`
  };
}
