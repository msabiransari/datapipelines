<#-- The standalone status document: no sample, or a bounded refusal. Packaged status sheet only. -->
<!DOCTYPE html>
<html lang="${lang}" dir="${dir}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>${s.title}</title>
<style>${s.style?no_esc}</style>
</head>
<body>
<main class="dp-status">
<h1><bdi>${s.title}</bdi></h1>
<p><bdi>${s.message}</bdi></p>
<#if s.code??><p class="dp-status-detail">${s.code}</p>
</#if>
<#if s.setting??><p class="dp-status-detail">${s.setting}</p>
</#if>
</main>
</body>
</html>
