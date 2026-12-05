(function () {
  var ABBREVIATIONS = /^(?:mr|mrs|ms|dr|prof|sr|jr|st|vs|etc|fig|no|vol|ch|pp|capt|col|gen|lt|sgt|rev|hon|pres|gov|sen|rep|jan|feb|mar|apr|jun|jul|aug|sep|sept|oct|nov|dec|a\.m|p\.m|u\.s|u\.s\.a|u\.k)$/i;
  var CONTINUATION_WORDS = /^(?:a|an|the|of|to|in|on|at|for|with|by|from|into|onto|about|after|before|under|over|between|through|and|or|but|so|if|as|than|that|this|these|those|my|your|his|her|its|our|their|is|was|are|were|be|been|being|have|has|had|do|does|did|will|would|shall|should|can|could|may|might|must|said|asked|told|not|no|ever|never|very|just|only|even|still|then|when|where|while|who|what|which|whose|i|he|she|we|they|you)$/i;
  var sentenceIndex = new Map();
  var wordNodeIndex = new Map();
  var imageNodeIndex = new Map();
  var overlayRoot = null;
  var sentenceLayer = null;
  var wordLayer = null;
  var activeHighlight = null;
  var highlightedImage = null;
  var lastSentenceId = null;
  var lastWordTop = null;

  function chapter(node) {
    var source = node.closest('[data-reader-chapter]');
    return Number(source && source.getAttribute('data-reader-chapter')) || 0;
  }

  function keyOf(ch, idx) {
    return ch + ':' + idx;
  }

  function install() {
    var words = {}, images = {};
    wordNodeIndex.clear();
    imageNodeIndex.clear();
    document.querySelectorAll('#chapter-content .readbook-word').forEach(function (node) {
      var id = chapter(node), index = words[id] || 0;
      node.dataset.narrationChapter = id; node.dataset.narrationWord = index; words[id] = index + 1;
      wordNodeIndex.set(keyOf(id, index), node);
    });
    document.querySelectorAll('#chapter-content img').forEach(function (node) {
      if (node.closest('svg,math')) return;
      var id = chapter(node), index = images[id] || 0;
      node.dataset.narrationChapter = id; node.dataset.narrationImage = index; images[id] = index + 1;
      imageNodeIndex.set(keyOf(id, index), node);
    });
  }

  function ensureOverlay() {
    var stage = document.getElementById('page-stage');
    if (!stage) return false;
    if (overlayRoot && overlayRoot.isConnected) return true;
    overlayRoot = document.createElement('div');
    overlayRoot.id = 'readbook-narration-overlay';
    overlayRoot.setAttribute('aria-hidden', 'true');
    sentenceLayer = document.createElement('div');
    sentenceLayer.className = 'readbook-narration-sentence-layer';
    wordLayer = document.createElement('div');
    wordLayer.className = 'readbook-narration-word-layer';
    overlayRoot.appendChild(sentenceLayer);
    overlayRoot.appendChild(wordLayer);
    stage.appendChild(overlayRoot);
    return true;
  }

  function clearHighlight() {
    activeHighlight = null;
    lastSentenceId = null;
    lastWordTop = null;
    if (sentenceLayer) sentenceLayer.replaceChildren();
    if (wordLayer) wordLayer.replaceChildren();
    if (overlayRoot) overlayRoot.classList.remove('is-paused');
    if (highlightedImage) {
      highlightedImage.classList.remove('readbook-narration-image-active', 'readbook-narration-image-paused');
      highlightedImage = null;
    }
  }

  function blockOf(node) {
    var el = node.nodeType === Node.ELEMENT_NODE ? node : node.parentElement;
    if (!el) return null;
    var merged = el.closest('.readbook-sentence');
    if (merged) return merged;
    return el.closest('p,li,h1,h2,h3,h4,h5,h6,td,th,blockquote,pre,dt,dd,figcaption,section,article,div,[data-reader-chapter]');
  }

  function isParagraphBlock(el) {
    if (!el) return false;
    return el.tagName === 'P' || el.classList.contains('readbook-sentence');
  }

  function isHiddenOrIgnored(el) {
    if (!el) return true;
    if (el.closest('script,style,svg,math,[hidden],[data-readbook-silent]')) return true;
    var style = getComputedStyle(el);
    return style.display === 'none' || style.visibility === 'hidden';
  }

  function endsSentence(text, lastWordText) {
    if (!text) return false;
    var m = text.match(/([.!?…]+)(?:["”’'»)\]]*)\s*$/);
    if (!m) return false;
    var punct = m[1];
    if (punct !== '.') return true;
    if (!lastWordText) return true;
    if (ABBREVIATIONS.test(lastWordText)) return false;
    // Single-letter middle initial like "A." or "J."
    if (/^[A-Za-z]$/.test(lastWordText) && lastWordText !== 'I' && lastWordText !== 'a') return false;
    return true;
  }

  function hasUnclosedQuote(text) {
    var openCurly = (text.match(/“/g) || []).length;
    var closeCurly = (text.match(/”/g) || []).length;
    if (openCurly > closeCurly) return true;
    var straight = (text.match(/"/g) || []).length;
    return straight % 2 === 1;
  }

  function shouldContinueAcrossBlocks(prevBlock, nextBlock, sentenceText, lastWordText, nextWordText) {
    if (!isParagraphBlock(prevBlock) || !isParagraphBlock(nextBlock)) return false;
    var trimmed = sentenceText.trim();
    if (!trimmed) return false;
    if (/[.!?…:][”’"')\]]*$/.test(trimmed)) return false;
    // Trailing comma/semicolon/dash (including dialogue tag like "picture,”") always continues.
    if (/[,;—–-][”’"')\]]*$/.test(trimmed)) return true;
    if (nextWordText && /^[a-z]/.test(nextWordText)) return true;
    if (hasUnclosedQuote(trimmed)) return true;
    if (CONTINUATION_WORDS.test(lastWordText)) {
      var ps = getComputedStyle(prevBlock), ns = getComputedStyle(nextBlock);
      if (ps.fontSize === ns.fontSize && ps.fontWeight === ns.fontWeight && ps.textAlign !== 'center') {
        return true;
      }
    }
    return false;
  }

  function buildVisibleSentences(visibleWordSet, visiblePages) {
    sentenceIndex.clear();
    var content = document.getElementById('chapter-content');
    if (!content) return [];
    var filter = visiblePages ? {
      acceptNode: function (n) {
        if (n.nodeType === Node.ELEMENT_NODE && n.classList &&
            n.classList.contains('readbook-publisher-page') && !visiblePages.has(n)) {
          return NodeFilter.FILTER_REJECT;
        }
        return NodeFilter.FILTER_ACCEPT;
      }
    } : null;
    var walker = document.createTreeWalker(content, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT, filter);
    var sentences = [];
    var currentBlock = null;
    var currentWords = [];
    var currentNodes = [];
    var currentText = '';
    var pendingLeading = [];
    var pendingLeadingText = '';
    var lastWordText = '';
    var nextId = 0;

    function flush() {
      if (currentWords.length) {
        var id = nextId++;
        var wordKeys = currentWords.map(function (w) {
          return [Number(w.dataset.narrationChapter), Number(w.dataset.narrationWord)];
        });
        sentenceIndex.set(id, {id: id, words: currentWords.slice(), nodes: currentNodes.slice()});
        sentences.push({id: id, words: wordKeys});
      }
      currentWords = [];
      currentNodes = [];
      currentText = '';
      pendingLeading = [];
      pendingLeadingText = '';
      lastWordText = '';
    }

    var node;
    while ((node = walker.nextNode())) {
      if (node.nodeType === Node.ELEMENT_NODE) {
        if (node.matches('hr,img,svg,math,script,style,[hidden]')) {
          flush();
          currentBlock = null;
        }
        continue;
      }
      if (!node.length || isHiddenOrIgnored(node.parentElement)) continue;
      var wordEl = node.parentElement.closest('.readbook-word');
      if (wordEl) {
        if (!visibleWordSet.has(wordEl)) continue;
        var blk = blockOf(wordEl);
        var wordText = wordEl.textContent || '';
        if (currentBlock && blk !== currentBlock) {
          if (currentWords.length && shouldContinueAcrossBlocks(currentBlock, blk, currentText, lastWordText, wordText)) {
            currentBlock = blk;
            if (pendingLeading.length) {
              pendingLeading.forEach(function (seg) { currentNodes.push(seg); });
              currentText += ' ' + pendingLeadingText;
              pendingLeading = [];
              pendingLeadingText = '';
            } else {
              currentText += ' ';
            }
          } else {
            flush();
            currentBlock = blk;
          }
        } else if (!currentBlock) {
          currentBlock = blk;
        }
        if (!currentWords.length && pendingLeading.length) {
          pendingLeading.forEach(function (seg) { currentNodes.push(seg); });
          currentText += pendingLeadingText;
          pendingLeading = [];
          pendingLeadingText = '';
        }
        currentWords.push(wordEl);
        currentNodes.push(node);
        currentText += wordText;
        lastWordText = wordText;
        continue;
      }
      var textBlock = blockOf(node);
      var raw = node.data;
      if (!raw) continue;
      if (textBlock !== currentBlock) {
        // Defer deciding whether a new paragraph continues the previous sentence until its first visible word.
        var lead = raw.match(/^\s*([\s\S]*?)\s*$/);
        if (lead && lead[1]) {
          var startOffset = raw.indexOf(lead[1]);
          pendingLeading.push({node: node, start: startOffset, end: startOffset + lead[1].length});
          pendingLeadingText += lead[1];
        }
        continue;
      }
      if (!currentWords.length) {
        var leadSame = raw.match(/^\s*([\s\S]*?)\s*$/);
        if (leadSame && leadSame[1]) {
          var offsetSame = raw.indexOf(leadSame[1]);
          pendingLeading.push({node: node, start: offsetSame, end: offsetSame + leadSame[1].length});
          pendingLeadingText += leadSame[1];
        }
        continue;
      }
      // Look for the first sentence boundary inside the punctuation text node.
      var match = raw.match(/^([\s\S]*?[.!?…]+(?:["”’'»)\]]*))(?:\s+|$)/);
      if (match && endsSentence(match[1], lastWordText)) {
        currentNodes.push({node: node, start: 0, end: match[1].length});
        flush();
        var rest = raw.slice(match[1].length);
        var restLead = rest.match(/^\s*([\s\S]*?)\s*$/);
        if (restLead && restLead[1]) {
          var restStart = match[1].length + rest.indexOf(restLead[1]);
          pendingLeading.push({node: node, start: restStart, end: restStart + restLead[1].length});
          pendingLeadingText += restLead[1];
        }
      } else {
        currentNodes.push(node);
        currentText += raw;
      }
    }
    flush();
    return sentences;
  }

  function normalizeVerticalRect(r, element) {
    var left = r.left, right = r.right, top = r.top, bottom = r.bottom;
    var h = bottom - top;
    if (element && h > 0) {
      var cs = getComputedStyle(element);
      var fontSize = parseFloat(cs.fontSize) || 24;
      var lineHeight = parseFloat(cs.lineHeight);
      if (!Number.isFinite(lineHeight) || lineHeight <= 0) lineHeight = fontSize * 1.25;
      // Fonts with tall ascent/descent metrics (such as Charis) return glyph boxes taller than
      // CSS line-height, which would overlap neighboring lines. Trim to the true CSS line box.
      if (h > lineHeight) {
        var mid = (top + bottom) / 2;
        var lineTop = mid - lineHeight / 2;
        var lineBottom = mid + lineHeight / 2;
        top = Math.max(top, lineTop + 3);
        bottom = Math.min(bottom, lineBottom + 1);
      } else {
        var pad = Math.min(2, Math.max(0, (lineHeight - h) * 0.35));
        top -= pad;
        bottom += pad;
      }
    }
    return {left: left, right: right, top: top, bottom: bottom, height: bottom - top};
  }

  function visibleRectsForSegment(segment, viewport) {
    var range = document.createRange();
    var parent;
    if (segment.node) {
      range.setStart(segment.node, segment.start);
      range.setEnd(segment.node, segment.end);
      parent = segment.node.parentElement;
    } else {
      range.selectNodeContents(segment);
      parent = segment.parentElement;
    }
    var pane = parent && parent.closest('.readbook-text-window');
    var clip = pane ? pane.getBoundingClientRect() : viewport;
    var leftBound = Math.max(clip.left, viewport.left) - 1;
    var rightBound = Math.min(clip.right, viewport.right) + 1;
    var topBound = Math.max(clip.top, viewport.top) - 1;
    var bottomBound = Math.min(clip.bottom, viewport.bottom) + 1;
    var groupContainer = parent && parent.closest('.readbook-publisher-page');
    return Array.from(range.getClientRects()).filter(function (r) {
      return r.width > 0.5 && r.height > 0.5 &&
        r.left >= leftBound && r.right <= rightBound &&
        r.top >= topBound && r.bottom <= bottomBound;
    }).map(function (r) {
      var norm = normalizeVerticalRect(r, parent);
      norm.container = groupContainer;
      return norm;
    });
  }

  function mergeLineRects(rects, maxHorizontalGap) {
    if (!rects.length) return [];
    var sorted = rects.slice().sort(function (a, b) {
      return (a.top - b.top) || (a.left - b.left);
    });
    var lines = [];
    sorted.forEach(function (r) {
      var line = lines.find(function (l) {
        var overlap = Math.min(l.bottom, r.bottom) - Math.max(l.top, r.top);
        var minH = Math.min(l.bottom - l.top, r.bottom - r.top);
        return overlap > minH * 0.45 && r.left <= l.right + maxHorizontalGap && r.right >= l.left - maxHorizontalGap;
      });
      if (line) {
        line.left = Math.min(line.left, r.left);
        line.right = Math.max(line.right, r.right);
        line.top = Math.min(line.top, r.top);
        line.bottom = Math.max(line.bottom, r.bottom);
      } else {
        lines.push({left: r.left, right: r.right, top: r.top, bottom: r.bottom});
      }
    });
    lines.sort(function (a, b) { return (a.top - b.top) || (a.left - b.left); });
    // Enforce a crisp hairline breathing gap between consecutive wrapped lines in the same column.
    for (var i = 0; i + 1 < lines.length; i++) {
      var upper = lines[i], lower = lines[i + 1];
      if (upper.bottom > lower.top - 2) {
        var mid = (upper.bottom + lower.top) / 2;
        upper.bottom = Math.max(upper.top + 8, mid - 1);
        lower.top = Math.min(lower.bottom - 8, mid + 1);
      }
    }
    return lines;
  }

  function renderSentenceRects(layer, rects, stageRect, padX) {
    layer.replaceChildren();
    if (!rects.length) return;
    var frag = document.createDocumentFragment();
    rects.forEach(function (r) {
      var box = document.createElement('div');
      box.className = 'readbook-narration-sentence-box';
      box.style.left = (r.left - stageRect.left - padX) + 'px';
      box.style.top = (r.top - stageRect.top) + 'px';
      box.style.width = Math.max(2, (r.right - r.left) + padX * 2) + 'px';
      box.style.height = Math.max(8, r.bottom - r.top) + 'px';
      frag.appendChild(box);
    });
    layer.appendChild(frag);
  }

  function renderWordRects(layer, rects, stageRect, padX, sentenceChanged) {
    if (!rects.length) {
      layer.replaceChildren();
      lastWordTop = null;
      return;
    }
    if (rects.length === 1 && layer.children.length === 1) {
      var r = rects[0];
      var box = layer.firstElementChild;
      var nextTop = r.top - stageRect.top;
      var sameLine = !sentenceChanged && lastWordTop !== null && Math.abs(nextTop - lastWordTop) < 6;
      box.classList.toggle('is-gliding', sameLine);
      box.style.left = (r.left - stageRect.left - padX) + 'px';
      box.style.top = nextTop + 'px';
      box.style.width = Math.max(4, (r.right - r.left) + padX * 2) + 'px';
      box.style.height = Math.max(8, r.bottom - r.top) + 'px';
      lastWordTop = nextTop;
      return;
    }
    layer.replaceChildren();
    var frag = document.createDocumentFragment();
    rects.forEach(function (r) {
      var box = document.createElement('div');
      box.className = 'readbook-narration-word-box';
      box.style.left = (r.left - stageRect.left - padX) + 'px';
      box.style.top = (r.top - stageRect.top) + 'px';
      box.style.width = Math.max(4, (r.right - r.left) + padX * 2) + 'px';
      box.style.height = Math.max(8, r.bottom - r.top) + 'px';
      frag.appendChild(box);
    });
    layer.appendChild(frag);
    lastWordTop = rects.length === 1 ? (rects[0].top - stageRect.top) : null;
  }

  function paintHighlight(payload) {
    if (!payload) {
      clearHighlight();
      return;
    }
    if (!ensureOverlay()) return;
    var sentenceChanged = payload.sentenceId !== lastSentenceId;
    activeHighlight = payload;
    var stage = document.getElementById('page-stage');
    var scroller = document.getElementById('page-scroll');
    if (!stage || !scroller) return;
    var stageRect = stage.getBoundingClientRect();
    var viewport = scroller.getBoundingClientRect();
    var paused = !!payload.paused;
    overlayRoot.classList.toggle('is-paused', paused);

    if (highlightedImage) {
      highlightedImage.classList.remove('readbook-narration-image-active', 'readbook-narration-image-paused');
      highlightedImage = null;
    }

    var sentenceRects = [];
    if (typeof payload.sentenceId === 'number' && sentenceIndex.has(payload.sentenceId)) {
      var entry = sentenceIndex.get(payload.sentenceId);
      var rawSentenceRects = [];
      entry.nodes.forEach(function (seg) {
        visibleRectsForSegment(seg, viewport).forEach(function (r) { rawSentenceRects.push(r); });
      });
      // Keep column separation on two-column spreads and facing publisher pages.
      var avgHeight = rawSentenceRects.length
        ? rawSentenceRects.reduce(function (s, r) { return s + r.height; }, 0) / rawSentenceRects.length
        : 24;
      var byColumn = new Map();
      var midX = (viewport.left + viewport.right) / 2;
      var splitByMidX = !document.body.classList.contains('readbook-fixed') &&
        !document.body.classList.contains('readbook-publisher');
      rawSentenceRects.forEach(function (r) {
        var col = r.container || (splitByMidX ? ((r.left + r.right) / 2 < midX ? 0 : 1) : 0);
        if (!byColumn.has(col)) byColumn.set(col, []);
        byColumn.get(col).push(r);
      });
      byColumn.forEach(function (colRects) {
        mergeLineRects(colRects, Math.max(24, avgHeight * 1.4)).forEach(function (r) {
          sentenceRects.push(r);
        });
      });
    }
    if (sentenceChanged || !sentenceLayer.children.length) {
      renderSentenceRects(sentenceLayer, sentenceRects, stageRect, 6);
    }

    var wordRects = [];
    if (Array.isArray(payload.words) && payload.words.length) {
      var rawWordRects = [];
      payload.words.forEach(function (pair) {
        var node = wordNodeIndex.get(keyOf(pair[0], pair[1]));
        if (!node) return;
        var rects = window.__readbookVisibleRects ? window.__readbookVisibleRects(node, viewport) : Array.from(node.getClientRects());
        rects.forEach(function (r) { rawWordRects.push(normalizeVerticalRect(r, node)); });
      });
      wordRects = mergeLineRects(rawWordRects, 8);
    }
    renderWordRects(wordLayer, wordRects, stageRect, 5, sentenceChanged);
    lastSentenceId = typeof payload.sentenceId === 'number' ? payload.sentenceId : null;

    if (Array.isArray(payload.image) && payload.image.length === 2) {
      var img = imageNodeIndex.get(keyOf(payload.image[0], payload.image[1]));
      if (img) {
        img.classList.add('readbook-narration-image-active');
        if (paused) img.classList.add('readbook-narration-image-paused');
        highlightedImage = img;
      }
    }
  }

  window.__readbookNarrationHighlight = function (payload) {
    paintHighlight(payload);
  };
  window.__readbookNarrationClear = clearHighlight;

  window.__readbookNarrationPage = function () {
    clearHighlight();
    var viewport = document.getElementById('page-scroll').getBoundingClientRect();
    var fixed = document.body.classList.contains('readbook-fixed');
    function visible(node) {
      if (fixed) return true; // The whole fixed canvas is one printed spread.
      return window.__readbookVisibleRects(node, viewport).length > 0;
    }
    function isImageHidden(node) {
      if (getComputedStyle(node).visibility === 'hidden') return true;
      var content = document.getElementById('chapter-content');
      for (var cur = node; cur && cur !== content; cur = cur.parentElement) {
        if (cur.hidden || getComputedStyle(cur).display === 'none') return true;
      }
      return false;
    }
    function visibleImage(node) {
      if (node.closest('[data-readbook-silent]')) return false;
      if (fixed) return true;
      if (isImageHidden(node)) return false;
      if (window.__readbookVisibleRects(node, viewport).length > 0) return true;
      // When a visible illustration is still loading/decoding, check its laid-out box
      // so narration image cues are not missed while the bitmap decodes.
      var box = node.closest('.readbook-illustration');
      if (box && (!node.complete || node.naturalWidth === 0) && (node.getAttribute('src') || node.dataset.readbookSrc)) {
        return window.__readbookVisibleRects(box, viewport).length > 0;
      }
      return false;
    }
    var visiblePages = null;
    var wordCandidates, imageCandidates;
    if (!fixed && document.body.classList.contains('readbook-publisher')) {
      var pageEls = Array.from(document.querySelectorAll('#chapter-content > .readbook-publisher-page')).filter(function (page) {
        var pr = page.getBoundingClientRect();
        return pr.right > viewport.left + 1 && pr.left < viewport.right - 1;
      });
      visiblePages = new Set(pageEls);
      wordCandidates = [];
      imageCandidates = [];
      pageEls.forEach(function (page) {
        page.querySelectorAll('[data-narration-word]').forEach(function (w) { wordCandidates.push(w); });
        page.querySelectorAll('[data-narration-image]').forEach(function (img) { imageCandidates.push(img); });
      });
    } else {
      wordCandidates = Array.from(document.querySelectorAll('[data-narration-word]'));
      imageCandidates = Array.from(document.querySelectorAll('[data-narration-image]'));
    }
    var visibleWords = wordCandidates.filter(visible);
    var visibleWordSet = new Set(visibleWords);
    var sentences = fixed ? [] : buildVisibleSentences(visibleWordSet, visiblePages);
    return {
      words: visibleWords.map(function (n) {
        return [Number(n.dataset.narrationChapter), Number(n.dataset.narrationWord)];
      }),
      images: imageCandidates.filter(visibleImage).map(function (n) {
        return [Number(n.dataset.narrationChapter), Number(n.dataset.narrationImage)];
      }),
      sentences: sentences
    };
  };

  window.addEventListener('resize', function () {
    if (activeHighlight) {
      lastSentenceId = null;
      lastWordTop = null;
      paintHighlight(activeHighlight);
    }
  });

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', install, {once: true});
  else install();
})();
