<#-- DP Pages layout single-column@1: one main slot (behavior record §4). Fixed, packaged, never authored. -->
<!DOCTYPE html>
<html lang="${doc.lang}" dir="${doc.dir}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${doc.title}</title>
<meta name="description" content="${doc.description}">
<meta name="robots" content="${doc.robots}">
<#if doc.canonical??><link rel="canonical" href="${doc.canonical}">
</#if>
<#if doc.inlineStyle??><style>${doc.inlineStyle?no_esc}</style>
<#else><link rel="stylesheet" href="${doc.stylesheet}">
</#if>
<#if doc.runtime??><meta name="htmx-config" content="${doc.htmxConfig}">
<script src="${doc.runtime}" defer></script>
</#if>
</head>
<body>
<div class="dp-page">
<header class="dp-header"><img class="dp-logo" src="${doc.logo.src}" alt="${doc.logo.alt}" width="${doc.logo.w}" height="${doc.logo.h}"></header>
<#if doc.sampleLabel??><p class="dp-sample-label">${doc.sampleLabel}</p>
</#if>
<main id="dp-main">
<h1><bdi>${doc.title}</bdi></h1>
<@filters/>
<@slot name="main"/>
</main>
</div>
</body>
</html>
