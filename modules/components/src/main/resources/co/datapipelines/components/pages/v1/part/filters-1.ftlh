<#-- The generated GET filter form; read-only values in the saved sample (behavior record §4). -->
<#if f.action??><form class="dp-filters" method="get" action="${f.action}" aria-label="${f.label}">
<#list f.controls as control><label for="${control.id}"><span><bdi>${control.label}</bdi></span>
<#if control.kind == "select"><select id="${control.id}" name="${control.name}">
<#list control.options as option><option value="${option.value}"<#if option.selected> selected</#if>><bdi>${option.label}</bdi></option>
</#list></select>
<#elseif control.kind == "instant"><input id="${control.id}" name="${control.name}" type="text" inputmode="numeric" value="${control.value}" aria-describedby="${control.id}-utc"><small id="${control.id}-utc">${f.utc}</small>
<#elseif control.kind == "number"><input id="${control.id}" name="${control.name}" type="text" inputmode="decimal" value="${control.value}">
<#else><input id="${control.id}" name="${control.name}" type="${control.kind}" value="${control.value}">
</#if></label>
</#list><button type="submit">${f.submit}</button>
</form>
<#else><dl class="dp-filters" aria-label="${f.label}">
<#list f.controls as control><dt><bdi>${control.label}</bdi></dt><dd><bdi>${control.shown}</bdi></dd>
</#list></dl>
</#if>
