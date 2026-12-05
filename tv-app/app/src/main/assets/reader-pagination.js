(function () {
  var width = 1, height = 1, count = 1, index = 0, ready = false, initializing = false;
  var publisherPages = null;
  var fixedCanvas = null, largePrint = false, screens = null;
  function sourceContainer(content) {
    return content.querySelector(':scope > .readbook-epub-body') || content;
  }
  function installFixedCanvas(content) {
    var source = sourceContainer(content);
    if (source.children.length !== 1) return null;
    var canvas = source.firstElementChild, style = getComputedStyle(canvas);
    var w = parseFloat(style.width), h = parseFloat(style.height);
    if (style.position !== 'absolute' || style.backgroundImage === 'none' || w < 400 || h < 400) return null;
    document.body.classList.add('readbook-fixed');
    return {node: source === content ? canvas : source, canvas: canvas, width: w, height: h};
  }
  function layoutFixed(content) {
    content.style.columnWidth = 'auto'; content.style.width = width + 'px'; content.style.height = height + 'px';
    var scale = Math.min(width / fixedCanvas.width, (height - 44) / fixedCanvas.height);
    var style = fixedCanvas.node.style;
    style.position = 'absolute'; style.margin = '0';
    style.width = fixedCanvas.width + 'px'; style.height = fixedCanvas.height + 'px';
    style.transformOrigin = '0 0'; style.transform = 'scale(' + scale + ')';
    style.left = (width - fixedCanvas.width * scale) / 2 + 'px';
    style.top = (height - fixedCanvas.height * scale) / 2 + 'px';
    return 1;
  }
  function forcedBreak(node, before) {
    var style = getComputedStyle(node);
    return /^(always|page|left|right|column)$/.test(before ? style.breakBefore : style.breakAfter);
  }
  function illustration(node) {
    return !node.textContent.trim() && (node.matches('img') || node.querySelector('img'));
  }
  function pageAnchor(node) {
    return Array.from(node.querySelectorAll('a[id]')).some(function (a) { return /^p\d+$/.test(a.id); });
  }
  function installPublisherPages(content) {
    var source = sourceContainer(content);
    var sections = Array.from(source.children);
    if (largePrint && sections.length && sections.every(function (n) {
      return n.matches('section[data-reader-chapter]') && n.querySelector('.mbp_pagebreak');
    })) {
      return makePublisherPages(content, sections.map(function (section) {
        return Array.from(sourceContainer(section).children);
      }));
    }
    if (largePrint && source.querySelector(':scope > .mbp_pagebreak') && source.querySelectorAll('.mbp_pagebreak').length === 1) {
      return makePublisherPages(content, [sections]);
    }
    if (largePrint && source.children.length === 1 && source.firstElementChild.matches('.chapter')) {
      source = source.firstElementChild;
    }
    var nodes = Array.from(source.children), anchored = nodes.filter(pageAnchor).length >= 3;
    function pageBreak(node, before) {
      // Some editions put the page break on the last line inside the text wrapper.
      while (node) {
        if (forcedBreak(node, before)) return true;
        node = largePrint && (before ? node.firstElementChild : node.lastElementChild);
      }
      return false;
    }
    var info = nodes.map(function (node) {
      return {
        node: node,
        media: !!illustration(node),
        anchor: anchored ? pageAnchor(node) : false,
        breakBefore: pageBreak(node, true),
        breakAfter: pageBreak(node, false)
      };
    });
    if (!anchored) {
      var minCount = largePrint ? 1 : 2;
      var mediaCount = 0, breakCount = 0;
      for (var k = 0; k < info.length; k++) {
        if (info[k].media) mediaCount++;
        if (info[k].breakBefore || info[k].breakAfter) breakCount++;
      }
      if (mediaCount < minCount || breakCount < minCount) return null;
    }
    var groups = [], group = [], hasImage = false;
    function flush() {
      if (group.length) groups.push(group);
      group = []; hasImage = false;
    }
    info.forEach(function (item) {
      if (item.breakBefore || (anchored ? item.anchor : item.media && hasImage)) flush();
      group.push(item.node); hasImage = hasImage || item.media;
      if (item.breakAfter) flush();
    });
    flush();
    return makePublisherPages(content, groups);
  }
  function makePublisherPages(content, groups) {
    if (!largePrint && groups.length % 2) groups.push([]);
    document.body.style.fontFamily = getComputedStyle(document.body).fontFamily + ', serif';
    document.body.classList.add('readbook-publisher');
    content.replaceChildren();
    return groups.map(function (group, sourceIndex) {
      var page = document.createElement('div'), inner = document.createElement('div');
      page.dataset.sourcePage = sourceIndex;
      page.className = 'readbook-publisher-page'; inner.className = 'readbook-publisher-inner';
      page.appendChild(inner); content.appendChild(page);
      var media = [];
      group.forEach(function (node) {
        if (illustration(node)) {
          var box = document.createElement('div'); box.className = 'readbook-illustration';
          box.appendChild(node); inner.appendChild(box); media.push(box);
        } else inner.appendChild(node);
      });
      var typeStyles = largePrint ? [] : Array.from(inner.querySelectorAll('*')).filter(function (n) {
        return !n.closest('.readbook-illustration');
      }).map(function (n) { return {node: n, size: n.style.fontSize, line: n.style.lineHeight}; });
      return {page: page, inner: inner, media: media, typeStyles: typeStyles};
    });
  }
  function textHeight(page) {
    return Array.from(page.inner.children).reduce(function (sum, node) {
      if (node.classList.contains('readbook-illustration')) return sum;
      var style = getComputedStyle(node);
      return sum + node.getBoundingClientRect().height + (parseFloat(style.marginTop) || 0) + (parseFloat(style.marginBottom) || 0);
    }, 0);
  }
  // Keep the full background spread with its own live text. Fixed Kindle editions
  // provide one magnification target per hotspot, including text baked into the art.
  function fixedReadingPage(content, fixed) {
    var canvas = fixed.canvas, passages = [], hotspots = canvas.querySelectorAll('.mag-trigger[data-mag-target]');
    hotspots.forEach(function (hotspot) {
      var source = hotspot.textContent.trim() ? hotspot : document.getElementById(hotspot.dataset.magTarget);
      if (source && canvas.contains(source)) passages.push.apply(passages, source.querySelectorAll('p'));
    });
    if (!passages.some(function (p) { return /^nonindent/.test(p.className) && p.textContent.trim(); })) return null;
    var art = document.createElement('div');
    art.style.cssText = 'background-position:center;background-repeat:no-repeat;background-size:contain;width:100%;height:100%';
    art.style.backgroundImage = getComputedStyle(canvas).backgroundImage;
    var family = getComputedStyle(passages[0]).fontFamily;
    passages.forEach(function (p) {
      // The original line ends were calculated for the fixed canvas.
      p.querySelectorAll('br').forEach(function (br) { br.replaceWith(' '); });
      p.style.fontFamily = family;
    });
    document.body.classList.remove('readbook-fixed');
    var pages = makePublisherPages(content, [passages]);
    var page = pages[0], box = document.createElement('div');
    box.className = 'readbook-illustration'; box.appendChild(art);
    page.inner.prepend(box); page.media.push(box); page.fullSpread = true;
    return pages;
  }
  function softenLines(inner) {
    // These EPUBs often encode each line of a single sentence as a paragraph.
    // Keep word nodes and their source indices when letting that sentence wrap.
    Array.from(inner.querySelectorAll('p')).forEach(function (p) {
      if (p.parentElement.classList.contains('readbook-sentence') || p.querySelector('img')) return;
      var line = p, next = p.nextElementSibling, run;
      while (next && next.tagName === 'P' && !next.querySelector('img') && /^[a-z]/.test(next.textContent.trim()) &&
             line.textContent.trim() && !/[.!?…:][”’"']?$/.test(line.textContent.trim())) {
        if (!run) {
          run = document.createElement('div'); run.className = 'readbook-sentence';
          run.style.textAlign = getComputedStyle(p).textAlign;
          p.before(run); run.appendChild(p);
        }
        line = next; next = line.nextElementSibling;
        run.append(' ', line);
      }
    });
  }
  function layoutLargePrint(content) {
    content.style.display = 'flex'; content.style.columnWidth = 'auto'; content.style.padding = '0';
    content.style.width = width + 'px'; content.style.height = height + 'px';
    screens = [];
    var halfWidth = width / 2;
    // Pass 1 (writes only): normalize all pages at half-spread width before measuring.
    for (var pIdx = 0; pIdx < publisherPages.length; pIdx++) {
      var pageObj = publisherPages[pIdx];
      if (pageObj.original) {
        if (pageObj.page.classList.contains('readbook-wide')) {
          pageObj.inner.replaceChildren(...pageObj.original);
        }
      } else {
        softenLines(pageObj.inner);
        pageObj.original = Array.from(pageObj.inner.children);
      }
      pageObj.page.classList.remove('readbook-wide');
      pageObj.page.style.width = halfWidth + 'px';
      pageObj.page.style.height = height + 'px';
      pageObj.media.forEach(function (box) { box.style.height = '0px'; box.removeAttribute('data-readbook-silent'); });
    }
    // Pass 2 (reads only): single browser layout measures every publisher page.
    for (var mIdx = 0; mIdx < publisherPages.length; mIdx++) {
      var mp = publisherPages[mIdx];
      var innerH = mp.inner.clientHeight;
      var innerTop = mp.inner.getBoundingClientRect().top;
      var bottom = innerTop;
      for (var bIdx = 0; bIdx < mp.original.length; bIdx++) {
        var edge = mp.original[bIdx].getBoundingClientRect().bottom;
        if (edge > bottom) bottom = edge;
      }
      var reserve = mp.media.length ? Math.min(innerH * .24, 110) : 0;
      var budget = innerH - (bottom - innerTop);
      mp._innerH = innerH;
      mp._budget = budget;
      mp._fits = budget >= reserve && !mp.fullSpread;
    }
    // Pass 3 (writes only): apply spread image heights or construct wide-page containers.
    var entries = [];
    var wideTextEntries = [];
    function queueWidePage(p) {
      p.page.classList.add('readbook-wide');
      p.page.style.width = width + 'px';
      var art = document.createElement('div'), pane = document.createElement('div'), text = document.createElement('div');
      art.className = 'readbook-art'; pane.className = 'readbook-text-window'; text.className = 'readbook-text-columns';
      p.original.forEach(function (node) {
        (p.media.includes(node) ? art : text).appendChild(node);
      });
      pane.appendChild(text);
      if (p.media.length) p.inner.appendChild(art);
      if (!text.textContent.trim() && p.media.length) {
        art.style.flexBasis = '100%';
        entries.push({type: 'image', page: p.page});
        return;
      }
      p.inner.appendChild(pane);
      var h = Math.max(1, p._innerH - 24);
      text.style.maxHeight = h + 'px';
      var entry = {type: 'wide', p: p, pane: pane, text: text, h: h, parts: 1, cues: []};
      entries.push(entry);
      wideTextEntries.push(entry);
    }
    for (var i = 0; i < publisherPages.length; i += 2) {
      var a = publisherPages[i], b = publisherPages[i + 1];
      if (a._fits && (!b || b._fits)) {
        a.media.forEach(function (box) { box.style.height = Math.max(0, a._budget / a.media.length) + 'px'; });
        if (b) b.media.forEach(function (box) { box.style.height = Math.max(0, b._budget / b.media.length) + 'px'; });
        entries.push({type: 'spread', a: a, b: b});
      } else {
        queueWidePage(a);
        if (b) queueWidePage(b);
      }
    }
    // Pass 4 (batched reads -> writes -> reads): measure multi-column continuation on wide pages.
    if (wideTextEntries.length) {
      var needsHeight = [];
      for (var wIdx = 0; wIdx < wideTextEntries.length; wIdx++) {
        var item = wideTextEntries[wIdx];
        if (item.text.scrollHeight > item.h || item.text.scrollWidth > item.pane.clientWidth) {
          needsHeight.push(item);
        }
      }
      for (var nIdx = 0; nIdx < needsHeight.length; nIdx++) {
        // An explicit height enables horizontal continuation even for one long paragraph.
        needsHeight[nIdx].text.style.height = needsHeight[nIdx].h + 'px';
      }
      for (var cIdx = 0; cIdx < wideTextEntries.length; cIdx++) {
        var we = wideTextEntries[cIdx];
        var columnWidth = we.pane.getBoundingClientRect().width;
        we.parts = 1 + Math.round((we.pane.scrollWidth - we.pane.clientWidth) / Math.max(1, columnWidth));
        if (we.parts > 1 && we.p.media.length) {
          var pRef = we.p;
          var adjacentWord = function (blocks, last) {
            for (var block of blocks) {
              if (pRef.media.includes(block)) continue;
              var words = block.querySelectorAll('.readbook-word');
              if (last) {
                for (var wi = words.length - 1; wi >= 0; wi--) {
                  if (words[wi].getClientRects().length > 0) return words[wi];
                }
              } else {
                for (var wf = 0; wf < words.length; wf++) {
                  if (words[wf].getClientRects().length > 0) return words[wf];
                }
              }
            }
          };
          pRef.media.forEach(function (box) {
            var at = pRef.original.indexOf(box);
            var word = adjacentWord(pRef.original.slice(at + 1), false) || adjacentWord(pRef.original.slice(0, at).reverse(), true);
            if (word) we.cues.push({box: box, word: word});
          });
        }
      }
    }
    for (var eIdx = 0; eIdx < entries.length; eIdx++) {
      var ent = entries[eIdx];
      if (ent.type === 'spread') {
        screens.push({page: ent.a.page, pages: ent.b ? [ent.a.page, ent.b.page] : [ent.a.page]});
      } else if (ent.type === 'image') {
        screens.push({page: ent.page, pages: [ent.page]});
      } else {
        for (var part = 0; part < ent.parts; part++) {
          screens.push({page: ent.p.page, pages: [ent.p.page], pane: ent.pane, part: part, cues: ent.cues});
        }
      }
    }
    return Math.max(1, screens.length);
  }
  function layoutPublisher(content) {
    content.style.display = 'flex'; content.style.columnWidth = 'auto';
    content.style.padding = '0'; content.style.width = width + 'px';
    while (publisherPages.length && !publisherPages[publisherPages.length - 1].inner.children.length) {
      publisherPages.pop().page.remove();
    }
    for (var pageIndex = 0; pageIndex < publisherPages.length; pageIndex++) {
      var p = publisherPages[pageIndex];
      p.page.style.width = width / 2 + 'px'; p.page.style.height = height + 'px';
      p.inner.style.fontSize = '';
      p.typeStyles.forEach(function (s) { s.node.style.fontSize = s.size; s.node.style.lineHeight = s.line; });
      p.media.forEach(function (box) { box.style.height = '0px'; });
      var text = textHeight(p), available = p.inner.clientHeight;
      // A dense contents/list page must continue on another page rather than
      // shrink into unreadable type. Move whole paragraph blocks in order.
      if (text + p.media.length * 11 > available && p.inner.children.length > 1) {
        var rest = [];
        while (text > available * (p.media.length ? .7 : 1) && p.inner.children.length > 1) {
          var last = p.inner.lastElementChild; rest.unshift(last); last.remove();
          p.media = p.media.filter(function (n) { return p.inner.contains(n); });
          text = textHeight(p);
        }
        if (rest.length) {
          var nextPage = p.page.cloneNode(false), nextInner = p.inner.cloneNode(false);
          nextPage.appendChild(nextInner); rest.forEach(function (n) { nextInner.appendChild(n); });
          p.page.after(nextPage);
          var next = {page: nextPage, inner: nextInner,
            media: Array.from(nextInner.children).filter(function (n) { return n.classList.contains('readbook-illustration'); }),
            typeStyles: p.typeStyles.filter(function (s) { return nextInner.contains(s.node); })};
          p.typeStyles = p.typeStyles.filter(function (s) { return p.inner.contains(s.node); });
          publisherPages.splice(pageIndex + 1, 0, next);
        }
      }
      // Long publisher pages scale their type just enough to retain every line.
      // Images use the remaining space, never push a sentence off the screen.
      for (var attempt = 0; text > available && attempt < 5; attempt++) {
        var factor = Math.min(.96, available / text);
        var sizes = [p.inner].concat(p.typeStyles.map(function (s) { return s.node; })).map(function (node) {
          var style = getComputedStyle(node);
          return {node: node, font: parseFloat(style.fontSize), line: parseFloat(style.lineHeight)};
        });
        sizes.forEach(function (s) {
          s.node.style.fontSize = s.font * factor + 'px';
          if (Number.isFinite(s.line)) s.node.style.lineHeight = s.line * factor + 'px';
        });
        text = textHeight(p);
      }
      p.budget = Math.max(1, available - text - p.media.length * 10);
    }
    if (publisherPages.length % 2) {
      var lastPage = publisherPages[publisherPages.length - 1], blank = lastPage.page.cloneNode(false);
      var inner = lastPage.inner.cloneNode(false); blank.appendChild(inner); content.appendChild(blank);
      publisherPages.push({page: blank, inner: inner, media: [], typeStyles: [], budget: 0});
    }
    // Match the text baselines on facing pages with a leading illustration.
    for (var i = 0; i + 1 < publisherPages.length; i += 2) {
      var a = publisherPages[i], b = publisherPages[i + 1];
      if (a.media.length === 1 && b.media.length === 1 &&
          a.inner.firstElementChild === a.media[0] && b.inner.firstElementChild === b.media[0]) {
        a.budget = b.budget = Math.min(a.budget, b.budget);
      }
    }
    publisherPages.forEach(function (p) {
      p.media.forEach(function (box) { box.style.height = p.budget / p.media.length + 'px'; });
    });
    return Math.max(1, Math.ceil(publisherPages.length / 2));
  }
  function layoutColumns(content) {
    var pageWidth = width / 2;
    content.style.width = width + 'px'; content.style.minWidth = width + 'px';
    content.style.height = height + 'px'; content.style.columnWidth = pageWidth + 'px';
    content.style.columnGap = '0px';
    Array.from(content.querySelectorAll('*')).forEach(function (node) {
      if (forcedBreak(node, true)) node.style.breakBefore = 'column';
      if (forcedBreak(node, false)) node.style.breakAfter = 'column';
    });
    var images = Array.from(content.querySelectorAll('img'));
    images.forEach(function (img) { img.style.width = ''; img.style.height = ''; img.style.maxWidth = '100%'; });
    images.forEach(function (img) {
      var baseWidth = img.getBoundingClientRect().width || img.width || 0;
      if (!baseWidth) return;
      var target = Math.min(baseWidth * .8, pageWidth * .8);
      if (img.naturalWidth && img.naturalHeight) target = Math.min(target, height * .9 * img.naturalWidth / img.naturalHeight);
      img.style.width = target + 'px'; img.style.height = 'auto';
      img.style.maxWidth = 'none'; img.style.maxHeight = height * .9 + 'px';
    });
    // Subpixel rounding must not append an empty spread to an exact fit.
    return Math.max(1, Math.ceil((content.scrollWidth - .5) / width));
  }
  function layout() {
    var scroller = document.getElementById('page-scroll'), content = document.getElementById('chapter-content');
    width = Math.max(scroller.clientWidth, 1); height = Math.max(scroller.clientHeight, 1);
    if (fixedCanvas) count = layoutFixed(content);
    else if (!publisherPages) count = layoutColumns(content);
    else count = largePrint ? layoutLargePrint(content) : layoutPublisher(content);
    // Reserve the empty facing page on an odd final column. Otherwise the
    // browser clamps scrollLeft halfway through the last spread.
    var extent = document.getElementById('readbook-scroll-extent');
    if (!extent) {
      extent = document.createElement('div'); extent.id = 'readbook-scroll-extent';
      extent.style.cssText = 'position:absolute;left:0;top:0;height:1px;pointer-events:none';
      extent.setAttribute('aria-hidden', 'true'); scroller.appendChild(extent);
    }
    extent.style.width = (screens && screens.length ? screens[screens.length - 1].page.offsetLeft + width : count * width) + 'px';
    index = Math.max(0, Math.min(index, count - 1));
    showPage(index, ready);
    return count;
  }
  function isEffectivelyHidden(node) {
    var content = document.getElementById('chapter-content');
    for (var cur = node; cur && cur !== content; cur = cur.parentElement) {
      if (cur.hidden || getComputedStyle(cur).display === 'none') return true;
    }
    return false;
  }
  function hydrateImg(img, includeHidden) {
    if (!img || !img.dataset || !img.dataset.readbookSrc) return null;
    if (!includeHidden && isEffectivelyHidden(img)) return null;
    var src = img.dataset.readbookSrc;
    delete img.dataset.readbookSrc;
    img.src = src;
    return img;
  }
  function pagesForScreen(screenIndex) {
    if (screens && screens[screenIndex]) {
      return screens[screenIndex].pages || (screens[screenIndex].page ? [screens[screenIndex].page] : []);
    }
    if (publisherPages) {
      var first = publisherPages[screenIndex * 2], second = publisherPages[screenIndex * 2 + 1];
      var list = [];
      if (first) list.push(first.page);
      if (second) list.push(second.page);
      return list;
    }
    return [];
  }
  function hydrateScreenWindow(centerIndex) {
    if (!publisherPages) return;
    var order = [centerIndex, centerIndex + 1, centerIndex + 2, centerIndex - 1];
    order.forEach(function (idx) {
      if (idx < 0 || idx >= count) return;
      pagesForScreen(idx).forEach(function (pageEl) {
        pageEl.querySelectorAll('img[data-readbook-src]').forEach(function (img) {
          hydrateImg(img, false);
        });
      });
    });
  }
  function showPage(requested, shouldHydrate) {
    index = Math.max(0, Math.min(requested, count - 1));
    var scroller = document.getElementById('page-scroll');
    var screen = screens && screens[index];
    scroller.scrollLeft = screen ? screen.page.offsetLeft : index * width; scroller.scrollTop = 0;
    if (screen && screen.pane) {
      screen.pane.scrollLeft = Math.round(screen.part * screen.pane.getBoundingClientRect().width);
      screen.cues.forEach(function (cue) {
        cue.box.toggleAttribute('data-readbook-silent', !window.__readbookVisibleRects(cue.word, scroller.getBoundingClientRect()).length);
      });
    }
    if (shouldHydrate) hydrateScreenWindow(index);
    return index;
  }
  function waitForImages(imgList, timeoutMs) {
    if (!imgList.length) return Promise.resolve();
    var pending = imgList.map(function (img) {
      if (img.complete) return Promise.resolve();
      return new Promise(function (resolve) {
        img.addEventListener('load', resolve, {once: true});
        img.addEventListener('error', resolve, {once: true});
      });
    });
    return Promise.race([Promise.all(pending), new Promise(function (resolve) { setTimeout(resolve, timeoutMs); })]);
  }
  function loadedFontCount() {
    if (!document.fonts) return 0;
    var n = 0;
    document.fonts.forEach(function (f) { if (f.status === 'loaded') n++; });
    return n;
  }
  // A continuation can have offscreen columns whose rectangles cross behind
  // the illustration. Both word navigation and narration use the painted pane.
  window.__readbookVisibleRects = function (node, viewport) {
    var pane = node.closest('.readbook-text-window'), clip = pane ? pane.getBoundingClientRect() : viewport;
    return Array.from(node.getClientRects()).filter(function (r) {
      return r.width > 0 && r.height > 0 && r.left >= Math.max(clip.left, viewport.left) - 1 &&
        r.right <= Math.min(clip.right, viewport.right) + 1 && r.top >= Math.max(clip.top, viewport.top) - 1 &&
        r.bottom <= Math.min(clip.bottom, viewport.bottom) + 1;
    });
  };
  window.__readbookShowPage = function (requested) {
    return showPage(requested, true);
  };
  window.__readbookWaitForReady = function () {
    if (ready || initializing) return;
    initializing = true;
    var content = document.getElementById('chapter-content');
    largePrint = document.body.classList.contains('readbook-large-print');
    fixedCanvas = installFixedCanvas(content);
    if (largePrint && fixedCanvas) {
      publisherPages = fixedReadingPage(content, fixedCanvas);
      if (publisherPages) fixedCanvas = null;
    }
    if (!fixedCanvas && !publisherPages) publisherPages = installPublisherPages(content);

    var imagesToWait = [];
    if (publisherPages) {
      // Publisher/large-print pagination does not depend on .readbook-illustration intrinsic size.
      // Keep inline images inside text blocks synchronous so text height measurement stays exact.
      content.querySelectorAll('img').forEach(function (img) {
        if (!img.closest('.readbook-illustration')) {
          hydrateImg(img, false);
          if (img.getAttribute('src')) imagesToWait.push(img);
        }
      });
    } else {
      content.querySelectorAll('img[data-readbook-src]').forEach(function (img) {
        hydrateImg(img, true);
      });
      imagesToWait = Array.from(document.images);
    }

    var waits = [waitForImages(imagesToWait, 10000)];
    if (document.fonts && document.fonts.size > 0) {
      waits.push(Promise.race([document.fonts.ready, new Promise(function (resolve) { setTimeout(resolve, 6000); })]));
    }
    Promise.all(waits)
      .then(async function () {
        if (ready) return;
        var fontsBefore = loadedFontCount();
        var pageCount = layout();
        if (document.fonts && document.fonts.size > 0) {
          await Promise.race([document.fonts.ready, new Promise(function (resolve) { setTimeout(resolve, 6000); })]);
          if (loadedFontCount() !== fontsBefore) {
            await new Promise(function (resolve) { requestAnimationFrame(resolve); });
            pageCount = layout();
          }
        }
        ready = true;
        document.getElementById('chapter-content').style.visibility = 'visible';
        var sourcePages = screens ? screens.map(function (screen) { return screen.page.dataset.sourcePage; }) : [];
        window.ReadBookBridge.onLayoutReady(String(pageCount), sourcePages.join(','));
      });
  };
  window.addEventListener('resize', function () { if (ready) layout(); });
})();
