const insure = require('./insure');
const select = require('./select');
const crypto = require('../crypto');
const request = require('../request');
const { getManagedCacheStorage } = require('../cache');

const format = (song) => ({
	id: song.MUSICRID.split('_').pop(),
	name: song.SONGNAME,
	// duration: song.songTimeMinutes.split(':').reduce((minute, second) => minute * 60 + parseFloat(second), 0) * 1000,
	duration: song.DURATION * 1000,
	album: { id: song.ALBUMID, name: song.ALBUM },
	artists: song.ARTIST.split('&').map((name, index) => ({
		id: index ? null : song.ARTISTID,
		name,
	})),
});

const search = (info) => {
	// const keyword = encodeURIComponent(info.keyword.replace(' - ', ' '));
	// const url = `http://www.kuwo.cn/api/www/search/searchMusicBykeyWord?key=${keyword}&pn=1&rn=30`;
	// const cookie = process.env.KUWO_COOKIE || null;

	// return request('GET', url, {
	// 	referer: `http://www.kuwo.cn/search/list?key=${keyword}`,
	// 	secret: cookie
	// 		? (cookie.match(/Secret=([0-9a-f]{72})/) || [])[1]
	// 		: null,
	// 	cookie,
	// })
	// 	.then((response) => response.json())
	// 	.then((jsonBody) => {
	// 		if (!jsonBody || jsonBody.code !== 200 || jsonBody.data.total < 1)
	// 			return Promise.reject();
	// 		const list = jsonBody.data.list.map(format);
	// 		const matched = select(list, info);
	// 		return matched ? matched.id : Promise.reject();
	// 	});

	const keyword = encodeURIComponent(info.keyword.replace(' - ', ' '));
	const url =
		'http://search.kuwo.cn/r.s?&correct=1&vipver=1&stype=comprehensive&encoding=utf8' +
		'&rformat=json&mobi=1&show_copyright_off=1&searchapi=6&all=' +
		keyword;

	return request('GET', url)
		.then((response) => response.json())
		.then((jsonBody) => {
			if (
				!jsonBody ||
				jsonBody.content.length < 2 ||
				!jsonBody.content[1].musicpage ||
				jsonBody.content[1].musicpage.abslist.length < 1
			)
				return Promise.reject();
			return jsonBody.content[1].musicpage.abslist.map(format);
		});
};

// 酷我 convert_url2 对无版权/受限资源返回 type=1（bitrate=1），
// 其 url 是提示音（如“酷我音源已过期”），不能当作可用音源返回给播放器
const isUnavailable = (body) => /(?:^|\r?\n)type=1(?:\r?\n|$)/.test(body);

const track = (id) => {
	const url = crypto.kuwoapi
		? 'http://mobi.kuwo.cn/mobi.s?f=kuwo&q=' +
			crypto.kuwoapi.encryptQuery(
				'user=0&corp=kuwo&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk&p2p=1&type=convert_url2&sig=0&format=' +
					['flac', 'mp3']
						.slice(select.ENABLE_FLAC ? 0 : 1)
						.join('|') +
					'&rid=' +
					id
			)
		: 'http://antiserver.kuwo.cn/anti.s?type=convert_url&format=mp3&response=url&rid=MUSIC_' +
			id; // flac refuse
	// : 'http://www.kuwo.cn/url?format=mp3&response=url&type=convert_url3&br=320kmp3&rid=' + id // flac refuse

	return request('GET', url, { 'user-agent': 'okhttp/3.10.0' })
		.then((response) => response.body())
		.then((body) => {
			if (isUnavailable(body)) return Promise.reject();
			const url = (body.match(/http[^\s$"]+/) || [])[0];
			return url || Promise.reject();
		})
		.catch(() => insure().kuwo.track(id));
};

const cs = getManagedCacheStorage('provider/kuwo');

// 归一化名称：仅保留字母/数字/汉字，忽略空格与标点
const normalizeName = (name) =>
	(name || '').toString().toLowerCase().replace(/[^\p{L}\p{N}]/gu, '');

// 歌手是否匹配（任一方包含另一方即视为匹配，兼容 & / feat. / 组合等命名差异）
const isArtistMatched = (song, info) => {
	const targets = (info.artists || [])
		.map((artist) => normalizeName(artist.name))
		.filter(Boolean);
	const names = (song.artists || [])
		.map((artist) => normalizeName(artist.name))
		.filter(Boolean);
	if (targets.length === 0 || names.length === 0) return false;
	return targets.some((target) =>
		names.some((name) => name.includes(target) || target.includes(name))
	);
};

// 时长是否接近（±5s，与原 select 规则一致）
const isDurationMatched = (song, info) =>
	Boolean(song.duration) &&
	Boolean(info.duration) &&
	Math.abs(song.duration - info.duration) < 5 * 1e3;

// 候选筛选与排序：只保留「时长接近」或「歌手匹配」的结果，避免原曲不存在时误播同名翻唱/无关歌曲；
// 排序优先级：歌手匹配 > 时长更接近 > 搜索原顺序；
// 宽松兜底模式（info.loose，仅当所有音源都没匹配到对应歌曲时启用）直接按搜索原顺序取前 3 条
const pickCandidates = (list, info) => {
	if (info.loose) return list.slice(0, 3);
	return list
		.map((song, index) => ({ song, index }))
		.filter(
			({ song }) => isDurationMatched(song, info) || isArtistMatched(song, info)
		)
		.sort((a, b) => {
			const artistDiff =
				(isArtistMatched(a.song, info) ? 0 : 1) -
				(isArtistMatched(b.song, info) ? 0 : 1);
			if (artistDiff !== 0) return artistDiff;
			const durationDiff =
				Math.abs((a.song.duration || 0) - (info.duration || 0)) -
				Math.abs((b.song.duration || 0) - (info.duration || 0));
			return durationDiff !== 0 ? durationDiff : a.index - b.index;
		})
		.map(({ song }) => song)
		.slice(0, 3);
};

const check = (info) =>
	cs.cache(info, () => search(info)).then((list) => {
		const candidates = pickCandidates(list, info);
		const tryTrack = ([song, ...rest]) => {
			if (!song) return Promise.reject();
			return track(song.id).catch(() => tryTrack(rest));
		};
		return tryTrack(candidates);
	});

module.exports = { check, track };
