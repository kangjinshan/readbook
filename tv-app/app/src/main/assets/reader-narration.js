(function () {
  function chapter(node) {
    var source = node.closest('[data-reader-chapter]');
    return Number(source && source.getAttribute('data-reader-chapter')) || 0;
  }
  function install() {
    var words = {}, images = {};
    document.querySelectorAll('#chapter-content .readbook-word').forEach(function (node) {
      var id = chapter(node), index = words[id] || 0;
      node.dataset.narrationChapter = id; node.dataset.narrationWord = index; words[id] = index + 1;
    });
    document.querySelectorAll('#chapter-content img').forEach(function (node) {
      if (node.closest('svg,math')) return;
      var id = chapter(node), index = images[id] || 0;
      node.dataset.narrationChapter = id; node.dataset.narrationImage = index; images[id] = index + 1;
    });
  }
  window.__readbookNarrationPage = function () {
    var viewport = document.getElementById('page-scroll').getBoundingClientRect();
    var fixed = document.body.classList.contains('readbook-fixed');
    function visible(node) {
      if (fixed) return true; // The whole fixed canvas is one printed spread.
      return Array.from(node.getClientRects()).some(function (r) {
        return r.width > 0 && r.height > 0 && r.left >= viewport.left - 1 && r.right <= viewport.right + 1 &&
          r.top >= viewport.top - 1 && r.bottom <= viewport.bottom + 1;
      });
    }
    return {
      words: Array.from(document.querySelectorAll('[data-narration-word]')).filter(visible).map(function (n) {
        return [Number(n.dataset.narrationChapter), Number(n.dataset.narrationWord)];
      }),
      images: Array.from(document.querySelectorAll('[data-narration-image]')).filter(visible).map(function (n) {
        return [Number(n.dataset.narrationChapter), Number(n.dataset.narrationImage)];
      })
    };
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', install, {once: true});
  else install();
})();
