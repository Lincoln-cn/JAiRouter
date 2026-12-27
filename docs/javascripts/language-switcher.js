// JAiRouter 文档站点语言切换功能
// 文档部署在 /docs/（中文）与 /docs/en/（English），切换时只改写这两个前缀，
// 保留当前页面在文档中的路径。推广页（/ 与 /en/）有自己独立的语言入口。

(function() {
    'use strict';

    var DOCS_ROOT = '/docs';

    // 语言配置
    const LANGUAGES = {
        'zh': {
            name: '中文',
            code: 'zh-CN',
            path: '/docs/'
        },
        'en': {
            name: 'English',
            code: 'en',
            path: '/docs/en/'
        }
    };

    // 获取当前语言
    function getCurrentLanguage() {
        const path = window.location.pathname;
        if (path === DOCS_ROOT + '/en' || path.startsWith(DOCS_ROOT + '/en/')) {
            return 'en';
        }
        return 'zh';
    }

    // 把当前文档路径映射到目标语言，保留子路径（例如 /docs/security/ -> /docs/en/security/）
    function getLanguagePath(targetLang, currentPath) {
        let cleanPath = currentPath || window.location.pathname;

        if (cleanPath === DOCS_ROOT) {
            cleanPath = DOCS_ROOT + '/';
        }
        if (!cleanPath.startsWith(DOCS_ROOT + '/')) {
            return targetLang === 'en' ? LANGUAGES.en.path : LANGUAGES.zh.path;
        }

        // 先去掉 /docs，再去掉英文前缀，剩下的就是语言无关的文档内路径
        cleanPath = cleanPath.slice(DOCS_ROOT.length);
        cleanPath = cleanPath.replace(/^\/en(\/|$)/, '/');

        if (!cleanPath.startsWith('/')) {
            cleanPath = '/' + cleanPath;
        }

        // 添加目标语言前缀
        if (targetLang === 'en') {
            return cleanPath === '/' ? DOCS_ROOT + '/en/' : DOCS_ROOT + '/en' + cleanPath;
        }
        return DOCS_ROOT + cleanPath;
    }

    // 创建语言切换器
    function createLanguageSwitcher() {
        const switcher = document.createElement('div');
        switcher.className = 'language-switcher';
        switcher.setAttribute('aria-label', 'Language Switcher');
        
        const currentLang = getCurrentLanguage();
        const currentPath = window.location.pathname;
        
        Object.keys(LANGUAGES).forEach(langCode => {
            const lang = LANGUAGES[langCode];
            const link = document.createElement('a');
            link.href = getLanguagePath(langCode, currentPath);
            link.textContent = lang.name;
            link.setAttribute('hreflang', lang.code);
            link.setAttribute('title', `Switch to ${lang.name}`);
            
            if (langCode === currentLang) {
                link.className = 'active';
                link.setAttribute('aria-current', 'page');
            }
            
            // 添加点击事件
            link.addEventListener('click', function(e) {
                e.preventDefault(); // 阻止默认跳转，手动处理
                const targetLang = langCode;

                localStorage.setItem('preferred-language', targetLang);

                const targetPath = getLanguagePath(targetLang, window.location.pathname);
                window.location.href = targetPath;
            });

            switcher.appendChild(link);
        });

        return switcher;
    }

    // 初始化语言切换器
    function initLanguageSwitcher() {
        // 等待页面加载完成
        if (document.readyState === 'loading') {
            document.addEventListener('DOMContentLoaded', initLanguageSwitcher);
            return;
        }
        
        // 检查是否已存在语言切换器
        if (document.querySelector('.language-switcher')) {
            return;
        }

        // 创建并添加语言切换器
        const switcher = createLanguageSwitcher();
        document.body.appendChild(switcher);

        // 添加键盘快捷键支持
        document.addEventListener('keydown', function(e) {
            // Alt + L 切换语言
            if (e.altKey && e.key === 'l') {
                e.preventDefault();
                const currentLang = getCurrentLanguage();
                const targetLang = currentLang === 'zh' ? 'en' : 'zh';
                const targetPath = getLanguagePath(targetLang, window.location.pathname);
                window.location.href = targetPath;
            }
        });
    }

    // 添加搜索增强功能
    function enhanceSearch() {
        // 等待搜索框加载
        const searchInput = document.querySelector('.md-search__input');
        if (!searchInput) {
            setTimeout(enhanceSearch, 100);
            return;
        }
        
        // 添加搜索快捷键提示
        searchInput.setAttribute('placeholder', 
            getCurrentLanguage() === 'zh' ? '搜索文档... (Ctrl+K)' : 'Search docs... (Ctrl+K)'
        );
        
        // 添加 Ctrl+K 快捷键
        document.addEventListener('keydown', function(e) {
            if ((e.ctrlKey || e.metaKey) && e.key === 'k') {
                e.preventDefault();
                searchInput.focus();
            }
        });
    }
    
    // 添加页面性能监控
    function addPerformanceMonitoring() {
        if ('performance' in window) {
            window.addEventListener('load', function() {
                setTimeout(function() {
                    const perfData = performance.getEntriesByType('navigation')[0];
                    if (perfData) {
                        const loadTime = perfData.loadEventEnd - perfData.loadEventStart;
                        console.log(`Page load time: ${loadTime}ms`);
                        
                        // 如果加载时间过长，显示提示
                        if (loadTime > 3000) {
                            console.warn('Page load time is slow. Consider optimizing resources.');
                        }
                    }
                }, 0);
            });
        }
    }
    
    // 添加离线支持检测
    function addOfflineSupport() {
        if ('serviceWorker' in navigator) {
            // 这里可以注册 Service Worker 来支持离线访问
            console.log('Service Worker support detected');
        }
        
        // 监听网络状态变化
        window.addEventListener('online', function() {
            console.log('Network connection restored');
        });
        
        window.addEventListener('offline', function() {
            console.log('Network connection lost');
        });
    }
    
    // 初始化所有功能
    function init() {
        initLanguageSwitcher();
        enhanceSearch();
        addPerformanceMonitoring();
        addOfflineSupport();
    }
    
    // 启动初始化
    init();
    
    // 导出全局函数供其他脚本使用
    window.JAiRouterDocs = {
        getCurrentLanguage: getCurrentLanguage,
        getLanguagePath: getLanguagePath,
        switchLanguage: function(langCode) {
            if (LANGUAGES[langCode]) {
                const targetPath = getLanguagePath(langCode, window.location.pathname);
                window.location.href = targetPath;
            }
        }
    };
    
})();
