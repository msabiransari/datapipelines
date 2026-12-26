<#-- navigation@1: a labelled nav of literal site-relative links; inert text in the saved sample. -->
<nav id="${c.id}" class="dp-nav" aria-label="${t.navigation}"><ul>
<#list c.links as link><li><#if link.href??><a href="${link.href}"><bdi>${link.label}</bdi></a><#else><span><bdi>${link.label}</bdi></span></#if></li>
</#list></ul></nav>
