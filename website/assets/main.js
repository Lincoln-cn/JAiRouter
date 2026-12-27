/* JAiRouter marketing site — progressive enhancement only. */
(function () {
  'use strict';

  /* 旧导航曾把“文档 / Docs”指向 #docs 区块；访问旧链接时直接进入 MkDocs 文档站。 */
  function redirectLegacyDocsHash() {
    if (window.location.hash !== '#docs') return;
    var isEnglish = document.documentElement.lang.indexOf('en') === 0;
    var target = isEnglish ? '/docs/en/' : '/docs/';
    /* Keep campaign parameters on legacy /#docs links so attribution is not
       lost when the browser is redirected into the documentation site. */
    if (window.location.search) target += window.location.search;
    window.location.replace(target);
  }
  redirectLegacyDocsHash();
  window.addEventListener('hashchange', redirectLegacyDocsHash);

  var header = document.querySelector('.site-header');
  function onScroll() {
    if (header) header.classList.toggle('is-scrolled', window.scrollY > 8);
  }
  onScroll();
  window.addEventListener('scroll', onScroll, { passive: true });

  /* Mobile navigation */
  var toggle = document.querySelector('.nav-toggle');
  var nav = document.getElementById('site-nav');
  if (toggle && nav) {
    var setNav = function (open) {
      toggle.setAttribute('aria-expanded', open ? 'true' : 'false');
      nav.classList.toggle('is-open', open);
      if (open) {
        toggle.setAttribute('aria-label', toggle.getAttribute('data-label-close') || 'Close navigation');
      } else {
        toggle.setAttribute('aria-label', toggle.getAttribute('data-label-open') || 'Open navigation');
      }
    };
    toggle.addEventListener('click', function () {
      setNav(!nav.classList.contains('is-open'));
    });
    nav.addEventListener('click', function (event) {
      if (event.target.closest('a')) setNav(false);
    });
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && nav.classList.contains('is-open')) {
        setNav(false);
        toggle.focus();
      }
    });
    window.addEventListener('resize', function () {
      if (window.innerWidth > 900) setNav(false);
    });
  }

  /* Copy buttons: read the text from a sibling code element so both HTML
     entities and highlighted spans copy correctly. */
  function fallbackCopy(text) {
    var area = document.createElement('textarea');
    area.value = text;
    area.setAttribute('readonly', '');
    area.style.position = 'fixed';
    area.style.top = '0';
    area.style.opacity = '0';
    document.body.appendChild(area);
    area.select();
    var ok = false;
    try {
      ok = document.execCommand('copy');
    } catch (error) {
      ok = false;
    }
    document.body.removeChild(area);
    return ok;
  }

  Array.prototype.forEach.call(document.querySelectorAll('.copy-btn'), function (btn) {
    var label = btn.querySelector('.copy-label') || btn;
    var idle = btn.getAttribute('data-label-copy') || label.textContent;
    var timer = null;
    btn.addEventListener('click', function () {
      var target = document.getElementById(btn.getAttribute('data-copy-target') || '');
      var text = target ? target.textContent : '';

      var done = function (ok) {
        label.textContent = ok
          ? (btn.getAttribute('data-label-copied') || idle)
          : (btn.getAttribute('data-label-failed') || idle);
        btn.classList.toggle('is-copied', ok);
        if (ok && typeof window.jrTrack === 'function') {
          window.jrTrack('copy_launch_command', {
            placement: btn.getAttribute('data-copy-target') === 'install-cmd' ? 'hero' : 'start'
          });
        }
        if (timer) clearTimeout(timer);
        timer = setTimeout(function () {
          label.textContent = idle;
          btn.classList.remove('is-copied');
        }, 2200);
      };

      if (navigator.clipboard && window.isSecureContext) {
        navigator.clipboard.writeText(text).then(function () {
          done(true);
        }, function () {
          done(fallbackCopy(text));
        });
      } else {
        done(fallbackCopy(text));
      }
    });
  });
})();
