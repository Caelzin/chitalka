'use strict';

const main = document.querySelector('main');
const blocks = main.children;
let readingInset = 0;
const readingStyle = document.body.style;
const range = document.createRange();
let bookmarkPoints = JSON.parse(document.body.dataset.marks || '[]');
const gutter = document.createElement('div');
gutter.setAttribute('aria-hidden', 'true');
const readingWindow = document.createElement('div');
readingWindow.className = 'reading-window';
const readingContent = document.createElement('div');
readingContent.className = 'reading-content';
main.replaceWith(readingWindow);
readingWindow.append(readingContent);
readingContent.append(main, gutter);
let paged = document.body.dataset.paged === 'true';
let pages = [];
let currentPage = 0;
const initialPosition = [Number(document.body.dataset.block), Number(document.body.dataset.offset)];
let opening = true;
let pageAnchor = paged ? initialPosition : null;

const canSkipOffscreenLayout = typeof window.requestIdleCallback === 'function'
    && CSS.supports('content-visibility', 'auto') && CSS.supports('contain-intrinsic-block-size', '1px');
const optimizedBlocks = [];
let optimizationCursor = 0;
let optimizationTask = 0;
let optimizationHeight = null;
let optimizationBlocked = false;

function readingContentHeight() {
    return main.getBoundingClientRect().height - parseFloat(getComputedStyle(main).paddingTop);
}

function scheduleScrollOptimization() {
    if (paged || !canSkipOffscreenLayout || blocks.length < 600 || optimizationBlocked
            || optimizationCursor >= blocks.length || optimizationTask) return;
    optimizationTask = window.requestIdleCallback(() => {
        optimizationTask = 0;
        optimizationHeight ??= readingContentHeight();
        const batch = [];
        const end = Math.min(optimizationCursor + 96, blocks.length);
        for (; optimizationCursor < end; optimizationCursor++) {
            const block = blocks[optimizationCursor];
            const height = block.getBoundingClientRect().height;
            if (height > 0) batch.push([block, height]);
        }
        // Keep the measured geometry so offscreen blocks retain their exact scroll extent.
        for (const [block, height] of batch) {
            block.style.containIntrinsicBlockSize = 'auto ' + height + 'px';
            block.style.contentVisibility = 'auto';
            optimizedBlocks.push(block);
        }
        if (Math.abs(readingContentHeight() - optimizationHeight) > 1) {
            resetScrollOptimization();
            optimizationBlocked = true;
            return;
        }
        scheduleScrollOptimization();
    });
}

function resetScrollOptimization() {
    if (optimizationTask) window.cancelIdleCallback(optimizationTask);
    optimizationTask = 0;
    optimizationCursor = 0;
    optimizationHeight = null;
    optimizationBlocked = false;
    for (const block of optimizedBlocks) {
        block.style.removeProperty('content-visibility');
        block.style.removeProperty('contain-intrinsic-block-size');
    }
    optimizedBlocks.length = 0;
}

function characterRect(block, offset, measureOffscreen = false) {
    const measure = measureOffscreen && block.style.contentVisibility === 'auto';
    if (measure) block.style.contentVisibility = 'visible';
    const node = block.firstChild;
    range.setStart(node, offset);
    range.setEnd(node, offset + 1);
    const rect = range.getBoundingClientRect();
    if (measure) block.style.contentVisibility = 'auto';
    return rect;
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

function pageStart() {
    const {block, offset} = pages[currentPage] ?? {block: 0, offset: 0};
    return [block, offset];
}

function setPage(page) {
    currentPage = page;
    const {top, height} = pages[page];
    readingWindow.style.height = height + 'px';
    readingContent.style.top = -top + 'px';
}

function goToPage(page, preview = false) {
    if (!paged || page < 0 || page >= pages.length) return false;
    const changed = page !== currentPage;
    if (changed) setPage(page);
    if (preview) pageAnchor = null;
    else if (changed || pageAnchor === null) pageAnchor = pageStart();
    return changed;
}

function turnPage(direction) {
    return goToPage(currentPage + direction);
}

function pageState() {
    return {page: currentPage, pages: paged ? pages.length : 0};
}

function layoutPages(anchor) {
    const viewport = readingWindow.getBoundingClientRect();
    const available = document.documentElement.clientHeight - viewport.top
        - parseFloat(getComputedStyle(main).paddingBottom);
    if (viewport.width <= 0 || available <= 0 || blocks.length === 0) return false;

    const origin = readingContent.getBoundingClientRect().top;
    const lineMetrics = new Map();
    function metrics(index) {
        if (!lineMetrics.has(index)) {
            const block = blocks[index];
            const box = block.getBoundingClientRect();
            const glyphTop = characterRect(block, 0).top;
            const lastGlyphTop = characterRect(block, block.firstChild.length - 1).top;
            // Use the rendered line height, including the browser's subpixel rounding.
            lineMetrics.set(index, {
                glyphTop,
                blockTop: box.top - origin,
                height: box.height - (lastGlyphTop - glyphTop)
            });
        }
        return lineMetrics.get(index);
    }
    function lineTop(index, offset) {
        const {glyphTop, blockTop} = metrics(index);
        return blockTop + characterRect(blocks[index], offset).top - glyphTop;
    }

    // Slice the normal text flow at line boundaries in document order.
    const breaks = [];
    const tolerance = 1 / 32;
    let block = 0;
    let offset = 0;
    while (block < blocks.length) {
        const top = lineTop(block, offset);
        const height = Math.max(available, metrics(block).height);
        const bottom = top + height;
        const nextBlock = firstMatching(blocks.length,
            i => blocks[i].getBoundingClientRect().bottom - origin > bottom + tolerance);
        const nextOffset = nextBlock < blocks.length ? firstMatching(blocks[nextBlock].firstChild.length,
            i => lineTop(nextBlock, i) + metrics(nextBlock).height > bottom + tolerance) : 0;
        const nextTop = nextBlock < blocks.length ? lineTop(nextBlock, nextOffset) : bottom;
        breaks.push({block, offset, top, height: Math.min(height, nextTop - top)});
        block = nextBlock;
        offset = nextOffset;
    }
    pages = breaks;
    goTo(...anchor);
    renderBookmarkMarkers();
    return true;
}

function position(top = 0) {
    if (opening) return initialPosition;
    if (paged) return pageAnchor ?? pageStart();
    const index = firstMatching(blocks.length, i => blocks[i].getBoundingClientRect().bottom > top + 1);
    if (index >= blocks.length) return [Math.max(0, blocks.length - 1), 0];
    const block = blocks[index];
    const length = block.firstChild.length;
    const offset = firstMatching(length, i => characterRect(block, i).bottom > top + 1);
    return offset < length ? [index, offset] : [Math.min(index + 1, blocks.length - 1), 0];
}

function goTo(block, offset, visible = false) {
    const index = Math.max(0, Math.min(blocks.length - 1, block));
    const element = blocks[index];
    if (!element) return;
    const character = Math.max(0, Math.min(element.firstChild.length - 1, offset));
    if (paged) {
        pageAnchor = [index, character];
        if (pages.length) {
            const next = firstMatching(pages.length, i => pages[i].block > index
                || (pages[i].block === index && pages[i].offset > character));
            setPage(Math.max(0, next - 1));
        }
        return;
    }
    if (index === 0 && character === 0) {
        window.scrollTo(0, 0);
        return;
    }
    const rect = characterRect(element, character, true);
    const lineTop = rect.top - (parseFloat(getComputedStyle(element).lineHeight) - rect.height) / 2;
    window.scrollBy(0, Math.floor(lineTop - (visible ? readingInset : 0)));
}

function renderBookmarkMarkers() {
    const markers = document.createDocumentFragment();
    const seen = new Set();
    const origin = readingContent.getBoundingClientRect();
    const markerMargin = paged ? Math.max(3, main.getBoundingClientRect().left - origin.left
        + parseFloat(getComputedStyle(main).paddingLeft) - 8) : 0;
    for (const [index, offset] of bookmarkPoints) {
        const block = blocks[index];
        if (!block) continue;
        const rect = characterRect(block, Math.max(0, Math.min(block.firstChild.length - 1, offset)), !paged);
        const top = Math.round(rect.top - origin.top);
        if (seen.has(top)) continue;
        seen.add(top);
        const marker = document.createElement('span');
        marker.className = 'bookmark-mark';
        marker.style.top = top + 'px';
        if (paged) marker.style.left = markerMargin + 'px';
        marker.style.height = rect.height + 'px';
        markers.append(marker);
    }
    gutter.replaceChildren(markers);
}

function setBookmarkMarkers(points) {
    bookmarkPoints = points;
    renderBookmarkMarkers();
}

function setReadingInset(inset) {
    readingInset = inset;
}

function setPageLayout() {
    document.documentElement.classList.toggle('paged', paged);
    if (!paged) {
        pages = [];
        readingWindow.style.height = '';
        readingContent.style.top = '';
    }
}

function setReadingStyle(css, pagedMode, size) {
    const [index, offset] = position();
    const block = blocks[index];
    const changedMode = paged !== pagedMode;
    const top = !paged && window.scrollY > 0 && block ? characterRect(block, offset).top : null;
    resetScrollOptimization();
    readingStyle.cssText = 'font-size:' + size + 'px;' + css;
    if (changedMode) {
        paged = pagedMode;
        setPageLayout();
        window.scrollTo(0, 0);
    }
    if (paged) {
        layoutPages([index, offset]);
        return;
    }
    if (changedMode) {
        goTo(index, offset);
    } else if (top !== null) {
        const shift = characterRect(block, offset).top - top;
        if (shift !== 0) window.scrollBy(0, shift);
    }
    renderBookmarkMarkers();
    scheduleScrollOptimization();
}

function snapshot(visible = false) {
    const [block, offset] = paged && visible ? pageStart() : position(visible ? readingInset : 0);
    const excerpt = blocks[block]?.textContent.slice(offset, offset + 100).trim() || '';
    return {block, offset, excerpt, ...pageState()};
}

function restoreSyncedPosition(expected, target) {
    const [block, offset] = position();
    if (opening || block !== expected.block || offset !== expected.offset) return null;
    goTo(target.block, target.offset);
    return snapshot();
}

function restoreOpeningPosition() {
    if (!document.documentElement.clientWidth || !document.documentElement.clientHeight) return;
    if (paged) {
        if (!layoutPages(initialPosition)) return;
    } else {
        goTo(...initialPosition);
        renderBookmarkMarkers();
        scheduleScrollOptimization();
    }
    opening = false;
    document.documentElement.classList.remove('opening');
}

setPageLayout();
restoreOpeningPosition();
window.addEventListener('resize', () => {
    if (opening) {
        restoreOpeningPosition();
    } else if (paged) {
        layoutPages(position());
    } else {
        resetScrollOptimization();
        renderBookmarkMarkers();
        scheduleScrollOptimization();
    }
});

function findBookText(query) {
    const [block, offset] = position();
    const origin = {block, offset};
    const matches = [];
    if (!query) return {origin, matches, more: false};
    const pattern = new RegExp(query.replace(/[.*+?^${}()|[\]\\]/g, '\\$&'), 'giu');
    for (let index = 0; index < blocks.length; index++) {
        const text = blocks[index].textContent;
        pattern.lastIndex = 0;
        for (let match = pattern.exec(text); match; match = pattern.exec(text)) {
            if (matches.length === 200) return {origin, matches, more: true};
            const start = Math.max(0, match.index - 40);
            const end = Math.min(text.length, match.index + match[0].length + 60);
            const excerpt = (start ? '…' : '') + text.slice(start, end).trim() + (end < text.length ? '…' : '');
            matches.push({block: index, offset: match.index, excerpt});
        }
    }
    return {origin, matches, more: false};
}
