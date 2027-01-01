<#-- list@1: one projected STRING per row, with an optional same-site detail link. -->
<section id="${c.id}" class="dp-list"<#if c.pager??> aria-labelledby="${c.id}-h"</#if>>
<#if c.pager??><h2 id="${c.id}-h" class="dp-result-heading" tabindex="-1"<#if c.pager.autofocus> autofocus</#if>>${c.pager.heading}</h2>
</#if>
<#if c.unavailable><p class="dp-unavailable">${t.unavailable}</p>
<#elseif c.items?has_content><ul>
<#list c.items as item><li><#if item.href??><a href="${item.href}"><bdi>${item.text}</bdi></a><#else><bdi>${item.text}</bdi></#if></li>
</#list></ul>
<#else><p class="dp-empty">${t.empty}</p>
</#if>
<#if c.pager??><nav class="dp-pager" aria-label="${t.pager}">
<#if c.pager.previous??><#if c.pager.previous.href??><a id="${c.id}-prev" rel="prev" href="${c.pager.previous.href}"<#if c.pager.previous.fragment??> hx-get="${c.pager.previous.fragment}" hx-target="#${c.id}" hx-swap="outerHTML"</#if>>${t.previous}</a><#else><span id="${c.id}-prev">${t.previous}</span></#if>
</#if>
<#if c.pager.next??><#if c.pager.next.href??><a id="${c.id}-next" rel="next" href="${c.pager.next.href}"<#if c.pager.next.fragment??> hx-get="${c.pager.next.fragment}" hx-target="#${c.id}" hx-swap="outerHTML"</#if>>${t.next}</a><#else><span id="${c.id}-next">${t.next}</span></#if>
</#if>
</nav>
</#if>
</section>
