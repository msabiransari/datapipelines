<#-- table@1: a caption, header cells with scope and typed cells. -->
<section id="${c.id}" class="dp-table-block"<#if c.pager??> aria-labelledby="${c.id}-h"</#if>>
<#if c.pager??><h2 id="${c.id}-h" class="dp-result-heading" tabindex="-1"<#if c.pager.autofocus> autofocus</#if>>${c.pager.heading}</h2>
</#if>
<#if c.unavailable><p class="dp-unavailable">${t.unavailable}</p>
<#else><table class="dp-table"><caption><bdi>${c.caption}</bdi></caption>
<thead><tr><#list c.headers as header><th scope="col"><bdi>${header}</bdi></th></#list></tr></thead>
<tbody>
<#list c.rows as row><tr><#list row as cell><td><#if cell.datetime??><time datetime="${cell.datetime}">${cell.text}</time><#elseif cell.isolate><bdi>${cell.text}</bdi><#else>${cell.text}</#if></td></#list></tr>
</#list></tbody></table>
<#if !c.rows?has_content><p class="dp-empty">${t.empty}</p>
</#if>
</#if>
<#if c.pager??><nav class="dp-pager" aria-label="${t.pager}">
<#if c.pager.previous??><#if c.pager.previous.href??><a id="${c.id}-prev" rel="prev" href="${c.pager.previous.href}"<#if c.pager.previous.fragment??> hx-get="${c.pager.previous.fragment}" hx-target="#${c.id}" hx-swap="outerHTML"</#if>>${t.previous}</a><#else><span id="${c.id}-prev">${t.previous}</span></#if>
</#if>
<#if c.pager.next??><#if c.pager.next.href??><a id="${c.id}-next" rel="next" href="${c.pager.next.href}"<#if c.pager.next.fragment??> hx-get="${c.pager.next.fragment}" hx-target="#${c.id}" hx-swap="outerHTML"</#if>>${t.next}</a><#else><span id="${c.id}-next">${t.next}</span></#if>
</#if>
</nav>
</#if>
</section>
