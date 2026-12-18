const assert = require('node:assert/strict');
const { test } = require('node:test');
const { loadViewer } = require('./viewer-test-support.cjs');

const localeScripts = { en: 'latn', ar: 'arab', ru: 'cyrl', id: 'latn', jv: 'latn' };
const catalogs = Object.fromEntries([...Object.keys(localeScripts), 'zh', 'zh-TW'].map(id =>
    [id, require('../src/locales/' + id + '.json')]));

for (const [languages, lang, dir = 'ltr'] of [
    [['zh-Hant-CN'], 'zh-Hant'],
    [['zh-Hans-TW'], 'zh-Hans'],
    [['zh_HK'], 'zh-Hant'],
    [['zh-cmn-Hans'], 'zh-Hans'],
    [['cmn-TW'], 'zh-Hant'],
    [['zh-Latn', 'ru-Latn', 'ar'], 'ar', 'rtl'],
    [[null, 'en!', 'ru-Cyrl'], 'ru'],
    [['in-ID'], 'id'],
    [['jw'], 'jv'],
    [[], 'ar', 'rtl'],
    [['ru-Latn', 'xx'], 'en']
]) test('Language preferences ' + JSON.stringify(languages) + ' select ' + lang, () => {
    const documentElement = {};
    loadViewer('strings', { localeScripts, catalogs, document: { documentElement }, navigator: { languages, language: 'ar' } });
    assert.equal(documentElement.lang, lang);
    assert.equal(documentElement.dir, dir);
});
