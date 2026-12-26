const insure = require('./insure');
const select = require('./select');
const request = require('../request');
const { getManagedCacheStorage } = require('../cache');

const headers = {
	origin: 'https://h5.nf.migu.cn',
	referer: 'https://h5.nf.migu.cn/',
	ua: 'Android_migu',
	version: '6.8.8',
	aversionid: process.env.MIGU_COOKIE || '',
	channel: '014021I',
	subchannel: '014021I',
};

const format = (song) => {
	const album = (song.albums || [])[0] || {};
	return {
		id: song.id,
		name: song.name,
		album: { id: album.id, name: album.name },
		artists: (song.singers || []).map(({ id, name }) => ({ id, name })),
	};
};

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

const search = (info) => {
	const url =
		'https://c.musicapp.migu.cn/v1.0/content/search_all.do?' +
		new URLSearchParams({
			text: info.keyword,
			pageNo: 1,
			pageSize: 20,
			isCopyright: 1,
			sort: 1,
			searchSwitch: JSON.stringify({
				song: 1,
				album: 0,
				singer: 0,
				tagSong: 1,
				mvSong: 0,
				bestShow: 1,
			}),
		});

	return request('GET', url, headers)
		.then((response) => response.json())
		.then((jsonBody) => {
			const list = (((jsonBody || {}).songResultData || {}).result || [])
				.filter((song) => song && song.id)
				.map(format);
			if (list.length === 0) return Promise.reject();
			return list;
		});
};

const single = (id, format) => {
	const url =
		'https://app.c.nf.migu.cn/MIGUM2.0/strategy/listen-url/v2.4?' +
		'netType=01&resourceType=E&songId=' +
		encodeURIComponent(id.toString()) +
		'&toneFlag=' +
		format;

	return request('GET', url, {
		channel: '014000D',
		token: '',
		aversionid: headers.aversionid,
	})
		.then((response) => response.json())
		.then((jsonBody) => {
			const { audioFormatType, url: playUrl } = jsonBody.data || {};
			return audioFormatType === format && playUrl
				? playUrl
				: Promise.reject();
		});
};

const track = (id) =>
	Promise.all(
		['ZQ24', 'SQ', 'HQ', 'PQ']
			.slice(select.ENABLE_FLAC ? 0 : 2)
			.map((format) => single(id, format).catch(() => null))
	)
		.then((result) => result.find((url) => url) || Promise.reject())
		.catch(() => insure().migu.track(id));

const cs = getManagedCacheStorage('provider/migu');

// 咪咕搜索结果不含时长，按歌手名判断是否为对应歌曲；
// 仅当所有音源都未匹配到对应歌曲时才使用宽松模式（info.loose）取首条结果
const check = (info) =>
	cs.cache(info, () => search(info))
		.then((list) => {
			const matched = info.loose
				? list[0]
				: list.find((song) => isArtistMatched(song, info));
			return matched ? matched.id : Promise.reject();
		})
		.then(track);

module.exports = { check, track };
