(function () {
  var width = 1, height = 1, count = 1, index = 0, ready = false, initializing = false;
  var publisherPages = null;
  var fixedCanvas = null;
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
    return {node: source === content ? canvas : source, width: w, height: h};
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
    var source = sourceContainer(content), nodes = Array.from(source.children);
    var anchored = nodes.filter(pageAnchor).length >= 3;
    // Illustrated editions with publisher page boundaries need their image and
    // text kept together. Ordinary reflowable chapters retain the column reader.
    if (!anchored && (nodes.filter(illustration).length < 2 || nodes.filter(function (n) {
      return forcedBreak(n, false) || forcedBreak(n, true);
    }).length < 2)) return null;
    var groups = [], group = [], hasImage = false;
    function flush() {
      if (group.length) groups.push(group);
      group = []; hasImage = false;
    }
    nodes.forEach(function (node) {
      var media = !!illustration(node);
      if (forcedBreak(node, true) || (anchored ? pageAnchor(node) : media && hasImage)) flush();
      group.push(node); hasImage = hasImage || media;
      if (forcedBreak(node, false)) flush();
    });
    flush();
    if (groups.length % 2) groups.push([]);
    document.body.style.fontFamily = getComputedStyle(document.body).fontFamily + ', serif';
    document.body.classList.add('readbook-publisher');
    content.replaceChildren();
    return groups.map(function (group) {
      var page = document.createElement('div'), inner = document.createElement('div');
      page.className = 'readbook-publisher-page'; inner.className = 'readbook-publisher-inner';
      page.appendChild(inner); content.appendChild(page);
      var media = [];
      group.forEach(function (node) {
        if (illustration(node)) {
          var box = document.createElement('div'); box.className = 'readbook-illustration';
          box.appendChild(node); inner.appendChild(box); media.push(box);
        } else inner.appendChild(node);
      });
      var typeStyles = Array.from(inner.querySelectorAll('*')).filter(function (n) {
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
    count = fixedCanvas ? layoutFixed(content) : publisherPages ? layoutPublisher(content) : layoutColumns(content);
    // Reserve the empty facing page on an odd final column. Otherwise the
    // browser clamps scrollLeft halfway through the last spread.
    var extent = document.getElementById('readbook-scroll-extent');
    if (!extent) {
      extent = document.createElement('div'); extent.id = 'readbook-scroll-extent';
      extent.style.cssText = 'position:absolute;left:0;top:0;height:1px;pointer-events:none';
      extent.setAttribute('aria-hidden', 'true'); scroller.appendChild(extent);
    }
    extent.style.width = count * width + 'px';
    index = Math.max(0, Math.min(index, count - 1));
    scroller.scrollLeft = index * width; scroller.scrollTop = 0;
    return count;
  }
  window.__readbookShowPage = function (requested) {
    index = Math.max(0, Math.min(requested, count - 1));
    var scroller = document.getElementById('page-scroll');
    scroller.scrollLeft = index * width; scroller.scrollTop = 0;
    return index;
  };
  window.__readbookWaitForReady = function () {
    if (ready || initializing) return;
    initializing = true;
    var images = Array.from(document.images).map(function (img) {
      if (img.complete) return Promise.resolve();
      return new Promise(function (resolve) {
        img.addEventListener('load', resolve, {once: true}); img.addEventListener('error', resolve, {once: true});
      });
    });
    var assets = Promise.all(images.concat(document.fonts ? [document.fonts.ready] : []));
    Promise.race([assets, new Promise(function (resolve) { setTimeout(resolve, 10000); })])
      .then(async function () {
        if (ready) return;
        var content = document.getElementById('chapter-content');
        fixedCanvas = installFixedCanvas(content);
        if (!fixedCanvas) publisherPages = installPublisherPages(content);
        layout();
        if (document.fonts) await document.fonts.ready;
        await new Promise(function (resolve) { requestAnimationFrame(function () { requestAnimationFrame(resolve); }); });
        var pageCount = layout(); ready = true;
        document.getElementById('chapter-content').style.visibility = 'visible';
        window.ReadBookBridge.onLayoutReady(String(pageCount));
      });
  };
  window.addEventListener('resize', function () { if (ready) layout(); });
})();
