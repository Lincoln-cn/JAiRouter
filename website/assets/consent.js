/*
 * JAiRouter — privacy-first analytics & advertising loader.
 *
 * Shared by the static marketing pages (/ and /en/) and the MkDocs
 * documentation site (/docs/ and /docs/en/). No Google script is requested
 * before the visitor explicitly accepts. The choice is stored in
 * localStorage under "jairouter-consent-v1" and can be changed at any time
 * from a footer "Cookie settings" control.
 * Anonymous Cloudflare Web Analytics is loaded directly by the page
 * templates and is intentionally not gated by this loader.
 */
(function () {
  'use strict';

  var GA_ID = 'G-C3YPY477RC';
  var ADS_CLIENT = 'ca-pub-8229708772289943';
  var CONSENT_KEY = 'jairouter-consent-v1';

  var LANG = (document.documentElement.getAttribute('lang') || 'zh-CN').toLowerCase();
  var IS_EN = LANG.indexOf('en') === 0;
  var IS_DOCS = /^\/docs(\/|$)/.test(window.location.pathname);
  var PAGE_LANGUAGE = IS_EN ? 'en' : 'zh-CN';

  var memoryChoice = null;
  var trackingReady = false;
  var banner = null;
  var lastQuickstartPath = null;

  /* ---------- Consent storage ---------- */

  function readChoice() {
    try {
      var value = window.localStorage.getItem(CONSENT_KEY);
      return (value === 'accepted' || value === 'rejected') ? value : null;
    } catch (error) {
      return memoryChoice;
    }
  }

  function writeChoice(value) {
    memoryChoice = value;
    try {
      window.localStorage.setItem(CONSENT_KEY, value);
    } catch (error) {
      /* Storage can be blocked (private mode, strict settings). The choice
         still applies to this page view; a reload asks again. */
    }
  }

  /* Remove cookies that a previous un-gated version of the site may have set.
     Google cookies are normally readable by JavaScript; HttpOnly cookies are
     left to expire on their own or can be cleared in browser settings. */
  function clearAnalyticsCookies() {
    var host = window.location.hostname;
    var domains = ['', host];
    if (host.indexOf('.') !== -1) domains.push('.' + host);
    if (host.indexOf('www.') === 0) {
      var bare = host.slice(4);
      domains.push(bare, '.' + bare);
    }
    var paths = ['/'];
    var basePath = window.location.pathname.replace(/[^/]*$/, '');
    if (basePath && paths.indexOf(basePath) === -1) paths.push(basePath);

    if (document.cookie) {
      var names = document.cookie.split(';');
      var secure = window.location.protocol === 'https:' ? '; Secure' : '';
      for (var i = 0; i < names.length; i++) {
        var name = names[i].split('=')[0].replace(/^\s+|\s+$/g, '');
        if (!name || !/^(_ga|_gid$|_gat|_gcl_|__utm)/.test(name)) continue;
        for (var j = 0; j < domains.length; j++) {
          for (var k = 0; k < paths.length; k++) {
            document.cookie = name + '=; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Path=' + paths[k] +
              (domains[j] ? '; Domain=' + domains[j] : '') + '; SameSite=Lax' + secure;
          }
        }
      }
    }

    try {
      var stale = [];
      for (var s = 0; s < window.localStorage.length; s++) {
        var key = window.localStorage.key(s);
        if (key && /^(_ga|_gcl_)/.test(key)) stale.push(key);
      }
      for (var t = 0; t < stale.length; t++) window.localStorage.removeItem(stale[t]);
    } catch (error) {
      /* ignore blocked storage */
    }
  }

  /* ---------- Consent banner ---------- */

  var TEXT = IS_EN ? {
    region: 'Privacy and cookies',
    eyebrow: 'Privacy & cookies',
    title: 'You choose whether Google Analytics and ads run',
    text: 'This site always uses cookie-free Cloudflare Web Analytics for anonymous page counts. With your consent we also use Google Analytics to understand which pages and get-started actions are useful, and load Google AdSense on this site. If you decline, the site still works and no Google Analytics or advertising scripts are loaded.',
    policy: 'Read the privacy policy',
    note: 'You can change this at any time via “Cookie settings” in the footer.',
    reject: 'Decline',
    accept: 'Accept',
    close: 'Close',
    bannerLabel: 'Cookie consent settings'
  } : {
    region: '隐私与 Cookie',
    eyebrow: '隐私与 Cookie',
    title: '你可以决定是否启用 Google Analytics 与广告',
    text: '本站始终使用无 Cookie 的 Cloudflare Web Analytics 做匿名页面访问量统计。获得你的同意后，我们还会使用 Google Analytics 了解页面与接入按钮的使用情况，并加载 Google AdSense。拒绝后仍可正常浏览，不加载 Google Analytics 或广告脚本。',
    policy: '查看隐私政策',
    note: '你可以随时点击页脚的「Cookie 设置」更改选择。',
    reject: '拒绝',
    accept: '接受',
    close: '关闭',
    bannerLabel: 'Cookie 同意设置'
  };

  function policyHref() {
    return IS_EN ? '/en/privacy.html' : '/privacy.html';
  }

  function createBanner() {
    if (banner) return banner;
    banner = document.createElement('div');
    banner.id = 'jr-consent-banner';
    banner.className = 'jr-consent';
    banner.setAttribute('role', 'region');
    banner.setAttribute('aria-label', TEXT.bannerLabel);
    banner.hidden = true;
    banner.innerHTML =
      '<div class="jr-consent__inner">' +
        '<div class="jr-consent__copy">' +
          '<p class="jr-consent__eyebrow">' + TEXT.eyebrow + '</p>' +
          '<p class="jr-consent__title">' + TEXT.title + '</p>' +
          '<p class="jr-consent__text">' + TEXT.text + ' <a href="' + policyHref() + '">' + TEXT.policy + '</a></p>' +
          '<p class="jr-consent__note">' + TEXT.note + '</p>' +
        '</div>' +
        '<div class="jr-consent__actions">' +
          '<button type="button" class="jr-consent__btn jr-consent__btn--ghost" data-consent-reject>' + TEXT.reject + '</button>' +
          '<button type="button" class="jr-consent__btn jr-consent__btn--primary" data-consent-accept>' + TEXT.accept + '</button>' +
        '</div>' +
        '<button type="button" class="jr-consent__close" data-consent-close aria-label="' + TEXT.close + '">×</button>' +
      '</div>';

    banner.addEventListener('click', function (event) {
      var button = event.target && event.target.closest ? event.target.closest('button') : null;
      if (!button) return;
      if (button.hasAttribute('data-consent-accept')) {
        writeChoice('accepted');
        window.location.reload();
      } else if (button.hasAttribute('data-consent-reject')) {
        writeChoice('rejected');
        clearAnalyticsCookies();
        window.location.reload();
      } else if (button.hasAttribute('data-consent-close')) {
        banner.hidden = true;
      }
    });

    document.body.appendChild(banner);
    return banner;
  }

  function openBanner(moveFocus) {
    if (!banner) createBanner();
    var existing = readChoice();
    banner.hidden = false;
    var close = banner.querySelector('[data-consent-close]');
    if (close) close.hidden = !existing;
    if (moveFocus) {
      var target = existing && close ? close : banner.querySelector('[data-consent-accept]');
      if (target) target.focus();
    }
  }

  function bindDocumentControls() {
    document.addEventListener('click', function (event) {
      var opener = event.target && event.target.closest ? event.target.closest('[data-consent-open]') : null;
      if (!opener) return;
      event.preventDefault();
      openBanner(true);
    });
    document.addEventListener('keydown', function (event) {
      if (event.key === 'Escape' && banner && !banner.hidden && readChoice()) {
        banner.hidden = true;
      }
    });
  }

  /* Docs footer: injected links so MkDocs pages offer the same controls as
     the marketing footer without touching every Markdown file. */
  function addDocsFooterLinks() {
    if (!IS_DOCS) return;
    var copyright = document.querySelector('.md-copyright');
    if (!copyright || copyright.querySelector('.jr-docs-legal')) return;
    var wrap = document.createElement('span');
    wrap.className = 'jr-docs-legal';
    var link = document.createElement('a');
    link.href = policyHref();
    link.textContent = IS_EN ? 'Privacy policy' : '隐私政策';
    var separator = document.createTextNode(' · ');
    var button = document.createElement('button');
    button.type = 'button';
    button.setAttribute('data-consent-open', '');
    button.textContent = IS_EN ? 'Cookie settings' : 'Cookie 设置';
    wrap.appendChild(link);
    wrap.appendChild(separator);
    wrap.appendChild(button);
    copyright.appendChild(wrap);
  }

  /* ---------- GA4 + consent mode ---------- */

  function ensureGtag() {
    window.dataLayer = window.dataLayer || [];
    if (typeof window.gtag !== 'function') {
      window.gtag = function () {
        window.dataLayer.push(arguments);
      };
    }
  }

  function applyConsentMode() {
    ensureGtag();
    window.gtag('consent', 'default', {
      ad_storage: 'denied',
      ad_user_data: 'denied',
      ad_personalization: 'denied',
      analytics_storage: 'denied'
    });
    window.gtag('consent', 'update', {
      ad_storage: 'granted',
      ad_user_data: 'granted',
      ad_personalization: 'granted',
      analytics_storage: 'granted'
    });
  }

  function loadScript(src, marker) {
    var selector = marker === 'data-jr-adsense'
      ? 'script[src*="adsbygoogle.js"]'
      : 'script[' + marker + ']';
    if (document.querySelector(selector)) return;
    var script = document.createElement('script');
    script.async = true;
    script.src = src;
    if (marker === 'data-jr-adsense') {
      /* AdSense's head tag warns when unknown attributes are attached to it;
         detect the script by its src instead of adding a marker attribute. */
      script.crossOrigin = 'anonymous';
    } else {
      script.setAttribute(marker, '1');
    }
    (document.head || document.documentElement).appendChild(script);
  }

  function loadAdsScript() {
    loadScript('https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js?client=' + ADS_CLIENT, 'data-jr-adsense');
  }

  function pageLocation() {
    return window.location.origin + window.location.pathname + window.location.search;
  }

  function sendEvent(name, params) {
    if (!trackingReady || !name) return;
    var data = {};
    if (params) {
      for (var key in params) {
        if (Object.prototype.hasOwnProperty.call(params, key)) data[key] = params[key];
      }
    }
    data.page_location = pageLocation();
    if (!data.page_language) data.page_language = PAGE_LANGUAGE;
    if (!data.content_group) data.content_group = IS_DOCS ? 'docs' : 'marketing';
    data.transport_type = 'beacon';
    window.gtag('event', name, data);
  }

  window.jrTrack = function (name, params) {
    sendEvent(name, params || {});
  };

  function placementFor(element) {
    if (!element || !element.closest) return 'other';
    if (element.closest('.site-header') || element.closest('.md-header')) return 'nav';
    if (element.closest('.site-footer') || element.closest('.md-footer')) return 'footer';
    if (element.closest('.hero')) return 'hero';
    if (element.closest('.closing')) return 'closing';
    if (element.closest('#docs')) return 'docs_cards';
    return 'other';
  }

  function onDocumentClick(event) {
    if (!trackingReady) return;
    var target = event.target;
    if (!target || !target.closest) return;
    if (target.closest('#jr-consent-banner')) return;
    var anchor = target.closest('a[href]');
    if (!anchor) return;
    var href = anchor.getAttribute('href') || '';

    if (/^mailto:/i.test(href)) {
      var lower = href.toLowerCase();
      var channel = lower.indexOf('@gmail.com') !== -1 ? 'gmail'
        : (lower.indexOf('@qq.com') !== -1 ? 'qq' : 'other');
      sendEvent('contact_click', { channel: channel, placement: placementFor(anchor) });
    }

    if (/^https?:\/\/(www\.)?github\.com\/lincoln-cn\/jairouter(\/|$)/i.test(href)) {
      sendEvent('github_click', { placement: placementFor(anchor) });
    }

    if (!IS_DOCS) {
      try {
        var url = new URL(href, window.location.href);
        if (url.origin === window.location.origin && /^\/docs(\/|$)/.test(url.pathname)) {
          sendEvent('docs_open', { placement: placementFor(anchor), target_path: url.pathname });
        }
      } catch (error) {
        /* ignore unparseable links */
      }
    }
  }

  function setupFaqTracking() {
    var section = document.getElementById('faq');
    if (!section) return;
    var items = section.querySelectorAll('details');
    Array.prototype.forEach.call(items, function (item, index) {
      /* The first FAQ is rendered with the open attribute. Chrome emits a
         toggle event for that initial state after deferred scripts run, so
         remember the starting state and only count real user toggles. */
      var wasOpen = item.open;
      item.addEventListener('toggle', function () {
        if (item.open === wasOpen) return;
        wasOpen = item.open;
        if (item.open) sendEvent('faq_open', { faq_index: index });
      });
    });
  }

  function trackQuickstart() {
    var path = window.location.pathname;
    if (/^\/docs\/(?:en\/)?getting-started\/quick-start\/?$/.test(path)) {
      if (lastQuickstartPath !== path) {
        lastQuickstartPath = path;
        sendEvent('docs_quickstart_view', { content_group: 'docs' });
      }
    } else {
      lastQuickstartPath = null;
    }
  }

  function initMarketingTracking() {
    applyConsentMode();
    window.gtag('js', new Date());
    window.gtag('config', GA_ID, {
      send_page_view: false,
      page_language: PAGE_LANGUAGE,
      content_group: 'marketing'
    });
    window.gtag('event', 'page_view', {
      page_title: document.title,
      page_location: pageLocation(),
      page_language: PAGE_LANGUAGE,
      content_group: 'marketing',
      transport_type: 'beacon'
    });
    loadScript('https://www.googletagmanager.com/gtag/js?id=' + encodeURIComponent(GA_ID), 'data-jr-gtag');
    trackingReady = true;
    loadAdsScript();
  }

  function initFallbackPageView(group, path) {
    window.gtag('js', new Date());
    window.gtag('config', GA_ID, {
      send_page_view: false,
      page_language: PAGE_LANGUAGE,
      content_group: group
    });
    window.gtag('event', 'page_view', {
      page_title: document.title,
      page_location: pageLocation(),
      page_language: PAGE_LANGUAGE,
      content_group: group,
      transport_type: 'beacon'
    });
    loadScript('https://www.googletagmanager.com/gtag/js?id=' + encodeURIComponent(GA_ID), 'data-jr-gtag');
  }

  function initDocsTracking() {
    applyConsentMode();
    if (typeof window.__md_analytics === 'function') {
      /* Reuse Material's built-in GA4 integration: it configures the same
         property and wires the search and helpfulness-feedback events. */
      window.__md_analytics();
    } else {
      initFallbackPageView('docs');
    }
    trackingReady = true;
    loadAdsScript();

    var afterDom = function () {
      trackQuickstart();
      if (window.document$ && typeof window.document$.subscribe === 'function') {
        window.document$.subscribe(function () {
          trackQuickstart();
        });
      }
      window.addEventListener('popstate', trackQuickstart);
    };
    if (document.readyState === 'complete') afterDom();
    else document.addEventListener('DOMContentLoaded', afterDom);
  }

  /* ---------- Boot ---------- */

  function boot() {
    /* main.js redirects legacy /#docs links to the docs site. Do not start
       analytics on the temporary marketing page; the docs page will count it. */
    if (!IS_DOCS && window.location.hash === '#docs') return;

    createBanner();
    bindDocumentControls();
    addDocsFooterLinks();
    document.addEventListener('click', onDocumentClick);
    setupFaqTracking();

    var choice = readChoice();
    if (!choice) {
      clearAnalyticsCookies();
      openBanner(false);
      return;
    }
    if (choice === 'rejected') {
      clearAnalyticsCookies();
      return;
    }

    banner.hidden = true;
    if (IS_DOCS) initDocsTracking();
    else initMarketingTracking();
  }

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', boot);
  } else {
    boot();
  }
})();
