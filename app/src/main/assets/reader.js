'use strict';

const blocks = document.querySelectorAll('main > *');
let fontSize = Number(document.body.dataset.size);
let pinch = null;
const range = document.createRange();
let bookmarkPoints = JSON.parse(document.body.dataset.marks || '[]');
const gutter = document.createElement('div');
gutter.setAttribute('aria-hidden', 'true');
document.body.append(gutter);

function characterRect(block, offset) {
    const node = block.firstChild;
    range.setStart(node, offset);
    range.setEnd(node, offset + 1);
    return range.getBoundingClientRect();
}

function firstMatching(count, predicate) {
    let low = 0;
    let high = count;
    while (low < high) {
        const mid = Math.floor((low + high) / 2);
        if (predicate(mid)) high = mid;
        else low = mid + 1;
    }
    return low;
}

function position() {
    const index = firstMatching(blocks.length, i => blocks[i].getBoundingClientRect().bottom > 1);
    if (index >= blocks.length) return [Math.max(0, blocks.length - 1), 0];
    const block = blocks[index];
    const length = block.firstChild.length;
    const offset = firstMatching(length, i => characterRect(block, i).bottom > 1);
    return offset < length ? [index, offset] : [Math.min(index + 1, blocks.length - 1), 0];
}

function goTo(block, offset) {
    const element = blocks[Math.max(0, Math.min(blocks.length - 1, block))];
    if (!element) return;
    const rect = characterRect(element, Math.max(0, Math.min(element.firstChild.length - 1, offset)));
    const lineTop = rect.top - (parseFloat(getComputedStyle(element).lineHeight) - rect.height) / 2;
    window.scrollBy(0, Math.floor(lineTop));
}

function renderBookmarkMarkers() {
    const markers = document.createDocumentFragment();
    const seen = new Set();
    for (const [index, offset] of bookmarkPoints) {
        const block = blocks[index];
        if (!block) continue;
        const rect = characterRect(block, Math.max(0, Math.min(block.firstChild.length - 1, offset)));
        const top = Math.round(rect.top + window.scrollY);
        if (seen.has(top)) continue;
        seen.add(top);
        const marker = document.createElement('span');
        marker.className = 'bookmark-mark';
        marker.style.top = top + 'px';
        marker.style.height = rect.height + 'px';
        markers.append(marker);
    }
    gutter.replaceChildren(markers);
}

function setBookmarkMarkers(points) {
    bookmarkPoints = points;
    renderBookmarkMarkers();
}

function setEdgeReading(enabled) {
    if (document.body.classList.contains('edge-reading') === enabled) return;
    const main = document.querySelector('main');
    const scrollY = window.scrollY;
    const previousPadding = parseFloat(getComputedStyle(main).paddingTop);
    document.body.classList.toggle('edge-reading', enabled);
    if (scrollY > 0) {
        const newPadding = parseFloat(getComputedStyle(main).paddingTop);
        window.scrollTo(0, Math.max(0, scrollY + newPadding - previousPadding));
    }
    renderBookmarkMarkers();
}

function snapshot() {
    const [block, offset] = position();
    const excerpt = blocks[block]?.textContent.slice(offset, offset + 100).trim() || '';
    return {block, offset, excerpt, size: fontSize};
}

function distance(touches) {
    return Math.hypot(touches[0].clientX - touches[1].clientX, touches[0].clientY - touches[1].clientY);
}

document.addEventListener('touchstart', event => {
    if (event.touches.length !== 2) return;
    event.preventDefault();
    pinch = {distance: distance(event.touches), anchor: position(), size: fontSize};
}, {passive: false});

document.addEventListener('touchmove', event => {
    if (!pinch) return;
    event.preventDefault();
    if (event.touches.length !== 2 || pinch.distance === 0) return;
    const size = Math.max(12, Math.min(42, Math.round(pinch.size * distance(event.touches) / pinch.distance)));
    if (size === fontSize) return;
    fontSize = size;
    document.body.style.fontSize = size + 'px';
    goTo(...pinch.anchor);
    renderBookmarkMarkers();
}, {passive: false});

function endPinch(event) {
    if (event.touches.length < 2) pinch = null;
}
document.addEventListener('touchend', endPinch);
document.addEventListener('touchcancel', endPinch);
goTo(Number(document.body.dataset.block), Number(document.body.dataset.offset));

renderBookmarkMarkers();
window.addEventListener('resize', renderBookmarkMarkers);
