(function () {
  var selected = null;
  var phrases = new WeakMap(), painted = [];
  var preferredX = null, selectedY = null;
  function blockOf(node) {
    return node.closest('p,li,h1,h2,h3,h4,h5,h6,td,th,blockquote,pre,dt,dd,figcaption,section,div,[data-reader-chapter]');
  }
  function groupOf(node) {
    var phrase = phrases.get(node);
    // An edition may hide alternative text with CSS. Only painted words belong to a stop.
    return phrase && phrase.words.every(function (n) {
      return n.getClientRects().length && getComputedStyle(n).visibility === 'visible';
    }) ? phrase : null;
  }
  function clear() {
    painted.forEach(function (n) { n.style.backgroundColor = ''; });
    painted = [];
    selected = null;
    preferredX = selectedY = null;
  }
  function choose(node, box, keepX) {
    painted.forEach(function (n) { n.style.backgroundColor = ''; });
    selected = node;
    var phrase = groupOf(node);
    painted = phrase ? phrase.paint : [node];
    box = box || node.getBoundingClientRect();
    if (!keepX || preferredX === null) preferredX = (box.left + box.right) / 2;
    selectedY = (box.top + box.bottom) / 2;
    painted.forEach(function (n) { n.style.backgroundColor = 'rgba(186,201,155,.63)'; });
  }
  function lookup(node, resetColumn) {
    if (resetColumn || node !== selected) choose(node);
    var phrase = groupOf(node), words = phrase ? phrase.words : [node];
    var block = blockOf(node);
    var range = document.createRange();
    range.setStart(block, 0); range.setEndBefore(words[0]);
    var offset = range.toString().length;
    range.setStartBefore(words[0]); range.setEndAfter(words[words.length - 1]);
    var term = range.toString();
    var text = block.textContent;
    var start = Math.max(0, offset - 180), end = Math.min(text.length, offset + term.length + 180);
    if (start && /[\uDC00-\uDFFF]/.test(text[start])) start++;
    if (end < text.length && /[\uD800-\uDBFF]/.test(text[end - 1])) end--;
    window.ReadBookBridge.onWordSelected(JSON.stringify({word: term,
      context: text.slice(start, end), selectionStart: offset - start}));
  }
  function visibleWords() {
    var scroller = document.getElementById('page-scroll').getBoundingClientRect();
    var candidates;
    if (document.body.classList.contains('readbook-publisher')) {
      candidates = [];
      document.querySelectorAll('#chapter-content > .readbook-publisher-page').forEach(function (page) {
        var pr = page.getBoundingClientRect();
        if (pr.right > scroller.left + 1 && pr.left < scroller.right - 1) {
          page.querySelectorAll('.readbook-word').forEach(function (w) { candidates.push(w); });
        }
      });
    } else {
      candidates = Array.from(document.querySelectorAll('#chapter-content .readbook-word'));
    }
    return candidates.filter(function (word) {
      return window.__readbookVisibleRects(word, scroller).length > 0 && getComputedStyle(word).visibility === 'visible';
    });
  }
  window.__readbookWordMove = function (delta, vertical) {
    var words = visibleWords();
    if (!words.length) return false;
    var index = words.indexOf(selected);
    if (vertical && index >= 0) {
      var viewport = document.getElementById('page-scroll').getBoundingClientRect();
      var boxes = [];
      words.forEach(function (word) {
        window.__readbookVisibleRects(word, viewport).forEach(function (r) {
          boxes.push({node: word, left: r.left, right: r.right, top: r.top, bottom: r.bottom,
              column: Math.min(1, Math.max(0, Math.floor(((r.left + r.right) / 2 - viewport.left) / (viewport.width / 2))))});
        });
      });
      var current = boxes.filter(function (b) { return b.node === selected; })
        .sort(function (a, b) { return Math.abs((a.top + a.bottom) / 2 - selectedY) - Math.abs((b.top + b.bottom) / 2 - selectedY); })[0];
      if (!current) return true;
      var rows = [];
      boxes.filter(function (b) { return b.column === current.column; })
        .sort(function (a, b) { return a.top - b.top || a.left - b.left; })
        .forEach(function (b) {
          var row = rows.find(function (r) {
            return Math.min(r.bottom, b.bottom) - Math.max(r.top, b.top) > Math.min(r.bottom-r.top, b.bottom-b.top) / 2;
          });
          if (row) row.boxes.push(b);
          else rows.push({top: b.top, bottom: b.bottom, boxes: [b]});
        });
      var rowIndex = rows.findIndex(function (r) { return r.boxes.indexOf(current) >= 0; });
      var row = rows[rowIndex + (delta < 0 ? -1 : 1)];
      if (!row) return true;
      var x = preferredX === null ? (current.left + current.right) / 2 : preferredX;
      function distance(b) { return Math.max(b.left - x, x - b.right, 0); }
      row.boxes.sort(function (a, b) { return distance(a) - distance(b) ||
        Math.abs((a.left+a.right)/2-x)-Math.abs((b.left+b.right)/2-x); });
      choose(row.boxes[0].node, row.boxes[0], true);
      return true;
    }
    // Left/right move past every member. Up/down still target actual word rectangles.
    var target = index < 0 ? 0 : index;
    if (index >= 0 && delta) {
      var step = delta < 0 ? -1 : 1, group = groupOf(selected);
      var next = index + step;
      while (group && next >= 0 && next < words.length && phrases.get(words[next]) === group) next += step;
      if (next >= 0 && next < words.length) target = next;
    }
    choose(words[target]);
    return true;
  };
  window.__readbookWordSelectNarration = function (keys) {
    var words = visibleWords();
    if (!words.length) return false;
    var target = null;
    if (Array.isArray(keys)) {
      for (var i = 0; i < keys.length && !target; i++) {
        var pair = keys[i];
        if (!Array.isArray(pair) || pair.length !== 2) continue;
        var ch = String(pair[0]), idx = String(pair[1]);
        target = words.find(function (w) {
          return w.dataset.narrationChapter === ch && w.dataset.narrationWord === idx;
        });
      }
    }
    choose(target || words[0]);
    return true;
  };
  window.__readbookWordConfirm = function () { if (selected) lookup(selected); };
  window.__readbookWordClear = clear;
  function indexPhrases(content) {
    var walker = document.createTreeWalker(content, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
    var block = null, text = '', pieces = [], wordCount = 0;
    function flush() {
      if (wordCount > 1) {
        var index = 0;
        JSON.parse(window.ReadBookBridge.phraseRanges(text)).forEach(function (range) {
          while (index < pieces.length && pieces[index].start < range[0]) index++;
          var inside = [];
          while (index < pieces.length && pieces[index].start < range[1]) inside.push(pieces[index++]);
          var words = inside.filter(function (p) { return p.word; }).map(function (p) { return p.word; });
          if (words.length < 2) return;
          var paint = inside.map(function (p) {
            if (p.word) return p.word;
            // Paint the spaces too, including spaces between different inline styles.
            var space = document.createElement('span');
            p.node.parentNode.replaceChild(space, p.node);
            space.appendChild(p.node);
            return space;
          });
          var phrase = {words: words, paint: paint};
          words.forEach(function (word) { phrases.set(word, phrase); });
        });
      }
      text = ''; pieces = []; wordCount = 0;
    }
    function boundary() {
      // Batch whole paragraphs in one bridge call. A blank line is a hard
      // boundary for the shared matcher and never becomes part of a selection.
      if (text.length >= 16384) flush();
      else if (text && !text.endsWith('\n\n')) text += '\n\n';
    }
    var node;
    while ((node = walker.nextNode())) {
      if (node.nodeType === Node.ELEMENT_NODE) {
        if (node.matches('br,hr,img,svg,math,script,style,[hidden]')) boundary();
        continue;
      }
      if (!node.length || node.parentElement.closest('svg,math,script,style,[hidden]')) continue;
      var nextBlock = blockOf(node.parentElement);
      if (nextBlock !== block) { boundary(); block = nextBlock; }
      var word = node.parentElement.matches('.readbook-word') ? node.parentElement : null;
      pieces.push({node: node, word: word, start: text.length});
      if (word) wordCount++;
      text += node.data;
    }
    flush();
  }
  function install() {
    var content = document.getElementById('chapter-content');
    var walker = document.createTreeWalker(content, NodeFilter.SHOW_TEXT);
    var nodes = [], node;
    while ((node = walker.nextNode())) {
      if (!node.parentElement.closest('script,style,svg,math,.readbook-word')) nodes.push(node);
    }
    nodes.forEach(function (node) {
      var text = node.textContent, regex = /[A-Za-z]+(?:['’\-][A-Za-z]+)*/g;
      var fragment = document.createDocumentFragment(), last = 0, match;
      while ((match = regex.exec(text))) {
        if (match[0].length > 64) continue;
        fragment.appendChild(document.createTextNode(text.slice(last, match.index)));
        var span = document.createElement('span'); span.className = 'readbook-word';
        span.textContent = match[0];
        fragment.appendChild(span); last = match.index + match[0].length;
      }
      fragment.appendChild(document.createTextNode(text.slice(last)));
      node.parentNode.replaceChild(fragment, node);
    });
    indexPhrases(content);
    content.addEventListener('click', function (event) {
      if (event.button !== 0) return;
      var target = event.target && event.target.closest ? event.target.closest('.readbook-word') : null;
      if (!target || !content.contains(target)) return;
      event.preventDefault(); event.stopPropagation(); lookup(target, true);
    });
    content.addEventListener('mouseover', function (event) {
      if (event.target.matches('.readbook-word') && event.target !== selected) choose(event.target);
    });
  }
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', install, {once: true});
  else install();
})();
