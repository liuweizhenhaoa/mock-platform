import { readFileSync } from 'node:fs';
import path from 'node:path';
import { CONFIG_FILE_NAME, normalizeConfig } from './config.js';

/**
 * Node-only helper shared by the Vite plugin and tools. Reads and normalizes mock.config.json.
 */
export function loadConfigFile(configFile = CONFIG_FILE_NAME, root = process.cwd()) {
  const resolved = path.isAbsolute(configFile)
    ? configFile
    : path.resolve(root, configFile);
  let text;
  try {
    text = readFileSync(resolved, 'utf8');
  } catch (error) {
    throw new Error(`[mock-frontend-sdk] 无法读取配置文件 ${resolved}: ${error.message}`);
  }
  let parsed;
  try {
    parsed = JSON.parse(text);
  } catch (error) {
    throw new Error(`[mock-frontend-sdk] 配置文件不是合法 JSON (${resolved}): ${error.message}`);
  }
  return { config: normalizeConfig(parsed), path: resolved };
}
