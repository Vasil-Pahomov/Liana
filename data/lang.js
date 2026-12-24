// The language of the pages: Russian or English, whichever comes first among the languages the browser prefers;
// English when neither is among them. The pages are written in English with the Russian text next to it:
// data-ru of an element is for its own text, data-ru-placeholder and data-ru-aria-label for its attributes.
// The scripts take their texts from tr(). The titles of the effects and palettes come from the firmware.

const LANG = (navigator.languages || [navigator.language || '']).map(function(tag) {
	return tag.toLowerCase().split('-')[0];
}).find(function(lang) { return lang === 'ru' || lang === 'en'; }) || 'en';

function tr(en, ru) { return LANG === 'ru' ? ru : en; }

// The time of day, in minutes: 24 hours whatever the language
function clock(m) { return Math.floor(m / 60) + ':' + String(m % 60).padStart(2, '0'); }

document.addEventListener('DOMContentLoaded', function() {
	document.documentElement.lang = LANG;
	if (LANG !== 'ru') return;
	document.querySelectorAll('[data-ru]').forEach(function(el) {
		// the text may have a field next to it, in the same label
		for (const node of el.childNodes) {
			if (node.nodeType === Node.TEXT_NODE && node.data.trim() !== '') {
				node.data = el.getAttribute('data-ru');
				break;
			}
		}
	});
	['placeholder', 'aria-label'].forEach(function(name) {
		document.querySelectorAll('[data-ru-' + name + ']').forEach(function(el) {
			el.setAttribute(name, el.getAttribute('data-ru-' + name));
		});
	});
});
