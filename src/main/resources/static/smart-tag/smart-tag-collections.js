/* 智能收藏夹页面模块：由宿主通用渲染器以 <script src=moduleUrl> 加载，与宿主页同源。
 * 只调本插件自己的管理端 API（/api/plugins/smart-tag/**），不碰其它接口。
 * 渲染目标是当前 <script> 的父元素（宿主给区块留的容器）。
 * 注意：WorkSummary 只有作品类型 + id，标题需按 id 再调画廊接口；
 * 这里先展示作品 id 与它已有的 AI 标签，标题渲染等宿主画廊路由在运行时接好后再补。
 */
(function () {
  "use strict";
  var host = document.currentScript && document.currentScript.parentElement;
  if (!host) return;

  function el(tag, text) {
    var n = document.createElement(tag);
    if (text !== undefined && text !== null) n.textContent = text;
    return n;
  }

  function input(placeholder) {
    var n = el("input");
    n.type = "text";
    n.placeholder = placeholder;
    n.style.marginRight = "6px";
    return n;
  }

  var allInput = input("必须同时有的标签，逗号分隔");
  var anyInput = input("任意一个即可的标签，逗号分隔");
  var notInput = input("排除的标签，逗号分隔");
  var authorInput = input("作者名，逗号分隔");
  var aiSelect = el("select");
  [["any", "AI：不限"], ["yes", "AI：仅 AI 生成"], ["no", "AI：仅非 AI"]].forEach(function (o) {
    var opt = el("option", o[1]);
    opt.value = o[0];
    aiSelect.appendChild(opt);
  });
  var button = el("button", "筛选");
  var status = el("p");
  var list = el("ul");

  var form = el("div");
  [allInput, anyInput, notInput, authorInput, aiSelect, button].forEach(function (n) {
    form.appendChild(n);
  });
  host.appendChild(form);
  host.appendChild(status);
  host.appendChild(list);

  function tagsOf(artworkId) {
    return fetch("/api/plugins/smart-tag/tags?artworkId=" + artworkId)
      .then(function (r) { return r.ok ? r.json() : []; })
      .catch(function () { return []; });
  }

  button.addEventListener("click", function () {
    var params = new URLSearchParams();
    if (allInput.value.trim()) params.set("tags", allInput.value.trim());
    if (anyInput.value.trim()) params.set("anyTags", anyInput.value.trim());
    if (notInput.value.trim()) params.set("notTags", notInput.value.trim());
    if (authorInput.value.trim()) params.set("authorNames", authorInput.value.trim());
    params.set("ai", aiSelect.value);
    params.set("size", "20");
    status.textContent = "筛选中…";
    list.innerHTML = "";
    fetch("/api/plugins/smart-tag/collections/search?" + params.toString())
      .then(function (r) {
        if (!r.ok) throw new Error("HTTP " + r.status);
        return r.json();
      })
      .then(function (page) {
        status.textContent = "共 " + page.totalElements + " 件";
        (page.content || []).forEach(function (work) {
          var li = el("li", "作品 " + work.workId + "（" + work.workType + "）");
          list.appendChild(li);
          tagsOf(work.workId).then(function (tags) {
            if (tags.length) {
              li.textContent += " — " + tags.map(function (t) { return t.displayName; }).join("、");
            }
          });
        });
      })
      .catch(function (e) {
        status.textContent = "筛选失败：" + e.message;
      });
  });
})();
