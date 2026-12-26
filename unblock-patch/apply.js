/**
 * 为 UnblockNeteaseMusic 服务端脚本打音源匹配补丁
 *
 * 背景：
 * 1. 酷我 convert_url2 接口对无版权/受限资源返回 type=1（bitrate=1），
 *    其 url 是提示音（播放出来是“酷我音源已过期”语音），脚本原逻辑会把提示音当作可用音源返回。
 * 2. 原匹配策略仅按时长 ±5s 选前 5 条，不匹配时直接兜底 list[0]，且不校验歌手，
 *    容易误播同名翻唱/无关歌曲（如原曲不在酷我库中时）。
 *
 * 补丁后的匹配语义：
 * - 按音源顺序（FOLLOW_SOURCE_ORDER）依次严格匹配「对应歌曲」：
 *   酷我：候选需「时长接近（±5s）或歌手匹配」，按「歌手匹配 > 时长更接近 > 搜索顺序」排序；
 *   咪咕（搜索无时长字段）：按歌手匹配；
 *   全部音源都未匹配到对应歌曲时，才按顺序以宽松模式（info.loose）兜底取搜索结果首条。
 *
 * 用法：node unblock-patch/apply.js <unblock-server-dir>
 * 设备端实际运行打包产物 precompiled/app.js，因此源码与打包产物都需要打补丁。
 * 若上游代码变化导致片段匹配不到（或已含补丁），仅告警跳过，不阻塞构建。
 */
'use strict';

const fs = require('fs');
const path = require('path');

const targetDir = process.argv[2];
if (!targetDir) {
	console.error('[unblock-patch] 缺少目标目录参数');
	process.exit(1);
}

const readPatch = (file) => fs.readFileSync(path.join(__dirname, file), 'utf8');

// 各补丁的幂等特征标记
const MARKER_KUWO = 'type=1(?';
const MARKER_MIGU = 'info.loose';
const MARKER_BUNDLE_MIGU = 'e.loose?t[0]';
const MARKER_MATCH_SRC = 'loose: true';
const MARKER_MATCH_BUNDLE = 'loose:!0';

// 覆盖型源码文件：目标文件、补丁文件、已打标记、上游结构特征
const SOURCE_PATCHES = [
	{
		file: 'src/provider/kuwo.js',
		patch: 'kuwo.js',
		marker: MARKER_KUWO,
		signature: 'convert_url2',
	},
	{
		file: 'src/provider/migu.js',
		patch: 'migu.js',
		marker: MARKER_MIGU,
		signature: 'search_all.do',
	},
];

for (const { file, patch, marker, signature } of SOURCE_PATCHES) {
	const target = path.join(targetDir, file);
	if (!fs.existsSync(target)) {
		console.warn(`[unblock-patch] 跳过源码补丁，文件不存在: ${file}`);
		continue;
	}
	const current = fs.readFileSync(target, 'utf8');
	if (current.includes(marker)) {
		console.log(`[unblock-patch] ${file} 已含补丁，跳过`);
	} else if (!current.includes(signature)) {
		console.warn(`[unblock-patch] ${file} 结构与预期不符，跳过`);
	} else {
		fs.writeFileSync(target, readPatch(patch));
		console.log(`[unblock-patch] 已修补 ${file}`);
	}
}

// 源码 match.js：在 FOLLOW_SOURCE_ORDER 分支末尾追加「全部音源都未匹配到对应歌曲时宽松兜底」
const MATCH_SRC_OLD =
	"\t\tif (!audioData) {\n\t\t\tthrow 'No audioData!';\n\t\t}\n\t} else {";
const MATCH_SRC_NEW =
	'\t\t// 所有音源都未匹配到对应歌曲时，按配置顺序以宽松模式兜底\n' +
	'\t\tif (!audioData) {\n' +
	'\t\t\tfor (let i = 0; i < candidate.length; i++) {\n' +
	'\t\t\t\tconst source = candidate[i];\n' +
	'\t\t\t\ttry {\n' +
	'\t\t\t\t\taudioData = await getAudioFromSource(source, {\n' +
	'\t\t\t\t\t\t...audioInfo,\n' +
	'\t\t\t\t\t\tloose: true,\n' +
	'\t\t\t\t\t});\n' +
	'\t\t\t\t\tbreak;\n' +
	'\t\t\t\t} catch (e) {\n' +
	'\t\t\t\t\tif (e) {\n' +
	'\t\t\t\t\t\tif (e instanceof RequestCancelled) logger.debug(e);\n' +
	'\t\t\t\t\t\telse logger.error(e);\n' +
	'\t\t\t\t\t}\n' +
	'\t\t\t\t}\n' +
	'\t\t\t}\n' +
	'\t\t}\n\n' +
	"\t\tif (!audioData) {\n\t\t\tthrow 'No audioData!';\n\t\t}\n\t} else {";

const matchSrcFile = path.join(targetDir, 'src/provider/match.js');
if (!fs.existsSync(matchSrcFile)) {
	console.warn('[unblock-patch] 跳过源码补丁，文件不存在: src/provider/match.js');
} else {
	const current = fs.readFileSync(matchSrcFile, 'utf8');
	if (current.includes(MARKER_MATCH_SRC)) {
		console.log('[unblock-patch] src/provider/match.js 已含补丁，跳过');
	} else if (!current.includes(MATCH_SRC_OLD)) {
		console.warn('[unblock-patch] src/provider/match.js 结构与预期不符，跳过');
	} else {
		fs.writeFileSync(matchSrcFile, current.replace(MATCH_SRC_OLD, MATCH_SRC_NEW));
		console.log('[unblock-patch] 已修补 src/provider/match.js');
	}
}

// 打包产物 precompiled/app.js
const bundleFile = path.join(targetDir, 'precompiled/app.js');
if (!fs.existsSync(bundleFile)) {
	console.warn('[unblock-patch] 跳过打包产物补丁，文件不存在: precompiled/app.js');
} else {
	let bundle = fs.readFileSync(bundleFile, 'utf8');
	let changed = false;

	const replaceModule = (name, marker, startMark, endMark, chunk) => {
		if (bundle.includes(marker)) {
			console.log(`[unblock-patch] precompiled/app.js ${name}模块已含补丁，跳过`);
			return;
		}
		const start = bundle.indexOf(startMark);
		const end = start >= 0 ? bundle.indexOf(endMark, start) : -1;
		if (start < 0 || end < 0) {
			console.warn(`[unblock-patch] precompiled/app.js 未找到${name}模块，跳过`);
			return;
		}
		bundle = bundle.slice(0, start) + chunk + bundle.slice(end);
		changed = true;
		console.log(`[unblock-patch] 已修补 precompiled/app.js ${name}模块`);
	};

	replaceModule(
		'酷我',
		MARKER_KUWO,
		'4449(e,t,r){"use strict";',
		',9102(e,t,r){"use strict";',
		readPatch('kuwo.min.js').trim()
	);
	replaceModule(
		'咪咕',
		MARKER_BUNDLE_MIGU,
		'1573(e,t,r){"use strict";',
		',4482(e,t,r){"use strict";',
		readPatch('migu.min.js').trim()
	);

	if (bundle.includes(MARKER_MATCH_BUNDLE)) {
		console.log('[unblock-patch] precompiled/app.js match 兜底已含补丁，跳过');
	} else if (!bundle.includes('if(!c)throw"No audioData!"')) {
		console.warn('[unblock-patch] precompiled/app.js 未找到 match 兜底片段，跳过');
	} else {
		bundle = bundle.replace(
			'if(!c)throw"No audioData!"',
			'if(!c)for(let e=0;e<i.length;e++){let t=i[e];try{c=await y(t,{...a,loose:!0});break}catch(e){e&&(e instanceof p?h.debug(e):h.error(e))}}if(!c)throw"No audioData!"'
		);
		changed = true;
		console.log('[unblock-patch] 已修补 precompiled/app.js match 兜底');
	}

	if (changed) fs.writeFileSync(bundleFile, bundle);
}
