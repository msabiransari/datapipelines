<#-- passive-html@1: the validated passive tree, the single trusted insertion (behavior record §8). -->
<#if c.live><div id="${c.id}" class="dp-passive" hx-disable>${c.html?no_esc}</div>
<#else><div id="${c.id}" class="dp-passive">${c.html?no_esc}</div>
</#if>
