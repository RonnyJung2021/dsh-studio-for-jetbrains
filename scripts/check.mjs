#!/usr/bin/env node
// Pre-delivery checks for this repository; CHECK_OFFLINE=1 runs Gradle offline.

import { spawnSync } from 'node:child_process';
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
process.chdir(root);

const isWindows = process.platform === 'win32';
const offline = process.env.CHECK_OFFLINE === '1';
const tempDirs = [];

function log(title) {
  process.stdout.write(`\n== ${title} ==\n`);
}

function fail(message) {
  process.stdout.write(`FAIL: ${message}\n`);
  cleanup();
  process.exit(1);
}

function ok(message) {
  process.stdout.write(`ok: ${message}\n`);
}

function cleanup() {
  for (const dir of tempDirs) {
    try {
      rmSync(dir, { recursive: true, force: true });
    } catch {
      // Cleanup is best effort; failures are ignored.
    }
  }
}

function makeTemp(prefix) {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  tempDirs.push(dir);
  return dir;
}

function nodeRun(args) {
  const result = spawnSync(process.execPath, args, {
    cwd: root,
    stdio: 'inherit',
    env: process.env,
  });
  if (result.error) fail(`cannot run node ${args.join(' ')}: ${result.error.message}`);
  if (result.status !== 0) fail(`${args.join(' ')} exited with ${result.status}`);
}

function gradle(args) {
  const wrapper = isWindows ? 'gradlew.bat' : './gradlew';
  const all = [...args];
  if (offline) all.push('--offline');
  const env = {
    ...process.env,
    // Keep the Gradle cache inside the repository.
    GRADLE_USER_HOME: process.env.GRADLE_USER_HOME || join(root, '.gradle-user'),
    // verifyVendor must use the same node binary that runs this script.
    DSH_VENDOR_NODE: process.execPath,
  };
  const result = spawnSync(wrapper, all, {
    cwd: root,
    stdio: 'inherit',
    env,
    shell: isWindows,
  });
  if (result.error) fail(`cannot run ${wrapper}: ${result.error.message}`);
  if (result.status !== 0) fail(`${wrapper} ${all.join(' ')} exited with ${result.status}`);
}


function extractZip(zip, target) {
  mkdirSync(target, { recursive: true });
  const attempts = [
    ['unzip', ['-o', '-q', zip, '-d', target]],
    ['tar', ['-xf', zip, '-C', target]],
  ];
  for (const [command, args] of attempts) {
    const result = spawnSync(command, args, { cwd: root, stdio: 'ignore' });
    if (!result.error && result.status === 0) return true;
  }
  // Last resort: any JDK ships jar.
  const result = spawnSync('jar', ['xf', zip], { cwd: target, stdio: 'ignore' });
  return !result.error && result.status === 0;
}

function walkFiles(dir) {
  const out = [];
  const stack = [dir];
  while (stack.length) {
    const current = stack.pop();
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      const full = join(current, entry.name);
      if (entry.isDirectory()) stack.push(full);
      else if (entry.isFile()) out.push(full);
    }
  }
  return out;
}

function countEntries(dir) {
  let count = 0;
  const stack = [dir];
  while (stack.length) {
    const current = stack.pop();
    for (const entry of readdirSync(current, { withFileTypes: true })) {
      count += 1;
      if (entry.isDirectory()) stack.push(join(current, entry.name));
    }
  }
  return count;
}

function relativeEntries(dir) {
  return walkFiles(dir).map((file) => {
    const rel = file.slice(dir.length + 1);
    return isWindows ? rel.split('\\').join('/') : rel;
  });
}

function newestZip() {
  const dir = join(root, 'build', 'distributions');
  if (!existsSync(dir)) fail('build/distributions is missing; run the build first');
  const zips = readdirSync(dir)
    .filter((name) => name.endsWith('.zip'))
    .map((name) => join(dir, name))
    .sort((a, b) => statSync(b).mtimeMs - statSync(a).mtimeMs);
  if (zips.length === 0) fail('build/distributions has no .zip');
  return zips[0];
}


log('S1 build + structure check');
gradle(['buildPlugin', 'verifyPluginStructure', '-q']);

log('S1b telemetry self-test (contract / vectors / identity / outbox / backoff / events)');
gradle(['telemetrySelfTest', '-q']);

log('S1b+ platform self-test (candidates / paths / tags / permissions)');
gradle(['platformSelfTest', '-q']);

log('S2 jar contents (page plugin + telemetry + both bundles + plugin.xml)');
const zip = newestZip();
const zipDir = makeTemp('dsh-studio-check-zip-');
if (!extractZip(zip, zipDir)) fail(`cannot extract ${zip} (no unzip, tar or jar available)`);
const jars = walkFiles(zipDir).filter((file) => file.endsWith('.jar'));
if (jars.length !== 1) fail(`zip must contain exactly one jar, found ${jars.length}: ${jars.join(', ')}`);
const jar = jars[0];
const jarDir = makeTemp('dsh-studio-check-jar-');
if (!extractZip(jar, jarDir)) fail(`cannot extract ${jar}`);
const entries = relativeEntries(jarDir);
const entrySet = new Set(entries);

for (const required of [
  'page/package.json',
  'page/lib/index.js',
  'page/lib/client.js',
  'telemetry/contract.json',
  'telemetry/endpoint.txt',
  'telemetry-backend/package.json',
  'telemetry-backend/lib/index.js',
  'messages/DshBundle.properties',
  'messages/DshBundle_zh_CN.properties',
  'META-INF/plugin.xml',
]) {
  if (!entrySet.has(required)) fail(`jar is missing ${required}`);
}

const nativeFiles = entries.filter((entry) => /\.(so|dll|dylib|exe)$/i.test(entry));
if (nativeFiles.length > 0) fail(`jar ships native libraries: ${nativeFiles.slice(0, 5).join(', ')}`);
const bundledJre = entries.filter((entry) => /^(jbr|jre|runtime)\//i.test(entry) || /(^|\/)jre\//i.test(entry));
if (bundledJre.length > 0) fail(`jar ships a bundled runtime: ${bundledJre.slice(0, 5).join(', ')}`);

// Scan every entry, including .class constant pools, for build-machine paths.
const buildPathHits = [];
for (const entry of entries) {
  const text = readFileSync(join(jarDir, entry)).toString('latin1');
  for (const marker of ['/Applications/', '/Users/', 'C:\\Users\\']) {
    if (text.includes(marker)) buildPathHits.push(`${entry} -> ${marker}`);
  }
}
if (buildPathHits.length > 0) {
  fail(`jar embeds build-machine paths: ${buildPathHits.slice(0, 5).join(', ')}`);
}

const pluginXml = readFileSync(join(jarDir, 'META-INF', 'plugin.xml'), 'utf8');
const ideaVersion = /<idea-version[^>]*since-build="([^"]+)"[^>]*until-build="([^"]+)"/.exec(pluginXml);
if (!ideaVersion) fail('META-INF/plugin.xml has no <idea-version>');
if (ideaVersion[1] !== '262' || ideaVersion[2] !== '262.*') {
  fail(`idea-version is since=${ideaVersion[1]} until=${ideaVersion[2]}, expected 262 / 262.*`);
}

const entryCount = countEntries(jarDir);
process.stdout.write(`zip: ${jars.length} jar, ${entryCount} entries\n`);
process.stdout.write('native: none\n');
process.stdout.write('jre: none\n');
process.stdout.write('build-paths: none\n');
process.stdout.write(`idea-version: ${ideaVersion[1]} until ${ideaVersion[2]}\n`);
ok('page plugin + telemetry contract/backend + both bundles + plugin.xml are present');


log('S6 method table (host constants vs page script)');
const constants = readFileSync('src/main/kotlin/dev/dshstudio/jetbrains/DshConstants.kt', 'utf8');
const expectedMethods = [
  'hello',
  'editor.openFile',
  'editor.openUrl',
  'session.current',
  'session.create',
  'session.select',
  'reference.insert',
];
for (const method of expectedMethods) {
  if (!constants.includes(`"${method}"`)) fail(`DshConstants.kt is missing "${method}"`);
}
const client = readFileSync('src/main/resources/page/lib/client.js', 'utf8');
const capabilitiesDeclaration = /CAPABILITIES\s*=\s*\[([^\]]*)\]/.exec(client);
if (!capabilitiesDeclaration) fail('client.js has no CAPABILITIES array');
const capabilities = [...capabilitiesDeclaration[1].matchAll(/'([a-z.]+)'/g)]
  .map((match) => match[1])
  .sort();
const expectedCapabilities = ['reference.insert', 'session.create', 'session.current', 'session.select'];
if (capabilities.join(',') !== expectedCapabilities.join(',')) {
  fail(`page capabilities drifted: ${capabilities.join(', ')}`);
}
ok('7 host methods present; page declares the 4 expected capabilities');


log('S6b page paths normalize separators and drive letters');
for (const needle of [
  'function normalizePath(value)',
  "replace(/\\\\/g, '/')",
  'charAt(0).toUpperCase()',
  'normalizePath(target.path)',
  'normalizePath(absolute)',
]) {
  if (!client.includes(needle)) fail(`client.js is missing the path normalization fragment: ${needle}`);
}
ok('client.js normalizes \\ to / and upper-cases the drive letter before parsing');


log('S7 token never reaches the log');
const sandbox = join(root, 'build', 'idea-sandbox');
const ideaLogs = existsSync(sandbox)
  ? walkFiles(sandbox).filter((file) => file.endsWith(join('log_runIde', 'idea.log')))
  : [];
if (ideaLogs.length === 0) {
  process.stdout.write('skip: no runIde log yet\n');
} else {
  let leaks = 0;
  for (const file of ideaLogs) {
    leaks += (readFileSync(file, 'utf8').match(/token=[0-9A-Za-z]/g) || []).length;
  }
  if (leaks > 0) fail(`idea.log contains a plaintext token on ${leaks} line(s)`);
  ok('idea.log has no plaintext token');
}


log('S8 record and credential permissions');
if (isWindows) {
  process.stdout.write('skip: Windows has no POSIX permissions; protection relies on the user profile ACL\n');
} else {
  const home = process.env.HOME || '';
  for (const file of [join(home, '.dsh-studio', 'engine.json'), join(home, '.dsh', '.credentials.yaml')]) {
    if (!existsSync(file)) continue;
    const mode = statSync(file).mode & 0o777;
    if (mode !== 0o600) fail(`${file} is ${mode.toString(8)} (expected 600)`);
    ok(`${file} is 600`);
  }
}


log('S11 both bundles carry the same keys');
function propertyKeys(file) {
  const keys = [];
  for (const raw of readFileSync(file, 'utf8').split(/\r?\n/)) {
    const line = raw.trim();
    if (line === '' || line.startsWith('#') || line.startsWith('!')) continue;
    const index = line.indexOf('=');
    if (index < 0) continue;
    keys.push(line.slice(0, index).trim());
  }
  return keys;
}
const enKeys = propertyKeys('src/main/resources/messages/DshBundle.properties').sort();
const zhKeys = propertyKeys('src/main/resources/messages/DshBundle_zh_CN.properties').sort();
if (enKeys.join('\n') !== zhKeys.join('\n')) {
  const onlyEn = enKeys.filter((key) => !zhKeys.includes(key));
  const onlyZh = zhKeys.filter((key) => !enKeys.includes(key));
  fail(`bundle keys differ. only en: ${onlyEn.join(', ')} | only zh: ${onlyZh.join(', ')}`);
}
ok(`key sets are identical (${enKeys.length} keys)`);


log('S12 no Chinese string literals in Kotlin (comments excluded)');
const kotlinFiles = walkFiles(join(root, 'src', 'main', 'kotlin')).filter((file) => file.endsWith('.kt'));
const chineseHits = [];
for (const file of kotlinFiles) {
  let text = readFileSync(file, 'utf8');
  text = text.replace(/\/\*[\s\S]*?\*\//g, '');
  text = text.replace(/\/\/[^\n]*/g, '');
  for (const match of text.matchAll(/"((?:[^"\\]|\\.)*)"/g)) {
    if (/[\u4e00-\u9fff]/.test(match[1])) {
      chineseHits.push(`${file.slice(root.length + 1)}: ${match[1].slice(0, 40)}`);
    }
  }
}
if (chineseHits.length > 0) fail(`Chinese literals found:\n${chineseHits.join('\n')}`);
ok('user-visible strings all live in properties');


log('S13 platform judgment has a single home (Platform.kt)');
const platformOffenders = [];
for (const file of kotlinFiles) {
  const rel = file.slice(root.length + 1).split('\\').join('/');
  if (rel.endsWith('platform/Platform.kt')) continue;
  const text = readFileSync(file, 'utf8');
  if (/System\.getProperty\("os\.(name|arch)"/.test(text)) platformOffenders.push(rel);
}
if (platformOffenders.length > 0) fail(`os.name / os.arch read outside Platform.kt: ${platformOffenders.join(', ')}`);
ok('only platform/Platform.kt reads the OS identity');


log('S9 shared artifacts (vendor.json)');
nodeRun(['scripts/vendor-verify.mjs', '--mode=local']);
ok('shared artifacts match the manifest');

cleanup();
process.stdout.write('\nAll checks passed.\n');
