# GitHub Pages Deployment Configuration

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21  
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->



## Overview

The JAiRouter website and documentation are served from a single GitHub Pages deployment. The published tree is one site assembled from two parts:

- Site root (`/` and `/en/`): static marketing pages from the repository's `website/` directory (no build step)
- Documentation (`/docs/` and `/docs/en/`): built by MkDocs into `site/docs/`, then merged with the marketing pages by `docs.yml`

The `docs.yml` workflow runs on pushes to `master` / `main` that touch `docs/**`, `website/**`, the sitemap/redirect generator scripts, `mkdocs.yml` or the workflow itself.

## Configuration Steps

### 1. Enable GitHub Pages

1. Go to GitHub repository settings page
2. Scroll to "Pages" section
3. Under "Source", select "GitHub Actions"
4. Save settings

### 2. Custom Domain Configuration (Optional)

If you need to use a custom domain:

1. Set the domain in `website/CNAME` (it is copied to the root of the published artifact during the build)
2. Configure DNS records at your domain provider:
   - For the apex `jairouter.com`, use GitHub Pages A records plus a CNAME (example):
   - Type: A, value: 185.199.108.153, 185.199.109.153, 185.199.110.153, 185.199.111.153
   - Type: CNAME, name: www, value: lincoln-cn.github.io
   - For a subdomain: Type CNAME, name: your subdomain, value: lincoln-cn.github.io

Where canonical and hreflang URLs come from:

- Marketing pages: `https://jairouter.com/` and `https://jairouter.com/en/` (written in the HTML under `website/`)
- Documentation: `site_url` is `https://jairouter.com/docs/` (Chinese is the default locale); English docs live under `/docs/en/`
- Sitemap: `https://jairouter.com/sitemap.xml` (generated into `website/sitemap.xml` by `scripts/tools/generate_sitemap.py`)

### 3. Automatic Deployment Process

Documentation and marketing pages are deployed by the `docs.yml` workflow, which runs on pushes to **`master`** (the default branch of this repository):

1. Push to `master`
2. GitHub Actions builds the docs with `mkdocs build --strict --verbose -d site/docs`
3. `website/` is copied to the artifact root, merging marketing pages, docs, `CNAME`, `robots.txt` and `sitemap.xml`
4. Static redirect pages are generated for pre-migration documentation paths (`scripts/tools/generate_legacy_redirects.py`, pointing to the new URLs under `/docs/`)
5. The merged `site/` artifact is published to GitHub Pages

## Access URLs

- **Default URL**: https://lincoln-cn.github.io/JAiRouter
- **Custom Domain**: https://jairouter.com (requires DNS configuration)
- **Chinese site**: https://jairouter.com/
- **English site**: https://jairouter.com/en/
- **Chinese docs**: https://jairouter.com/docs/
- **English docs**: https://jairouter.com/docs/en/

## Deployment Status Check

You can check deployment status at:

1. "Actions" tab in GitHub repository
2. "Settings" > "Pages" page in GitHub repository
3. Green ✅ status will be displayed after successful deployment

## Troubleshooting

### Deployment Failure

1. Check GitHub Actions logs
2. Confirm `site_url`, `extra.alternate` and the `/docs/` prefix in `mkdocs.yml` match the published layout
3. Verify `website/index.html`, `website/en/index.html`, `site/docs/index.html` and `site/docs/en/index.html` all exist
4. Verify `docs/javascripts/language-switcher.js` uses the `/docs/` and `/docs/en/` prefixes

### Custom Domain Inaccessible

1. Check if DNS configuration is correct
2. Wait for DNS propagation (may take several hours)
3. Confirm `website/CNAME` is correct and that `CNAME` exists at the root of the merged artifact

### Page Display Issues

1. Clear browser cache
2. Check if links in documentation are correct
3. Verify image and resource file paths
