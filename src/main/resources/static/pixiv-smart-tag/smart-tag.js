/* 智能标签页面脚本：只调本插件自己的管理端 API（/api/plugins/smart-tag/**）。
 * 单件打标签、批量任务（启动 / 查进度 / 恢复）、智能收藏夹筛选都在本页完成，
 * 结果直接渲染在本页对应区块里。 */
(function () {
  "use strict";

  function $(id) { return document.getElementById(id); }

  function request(path, options) {
    return fetch(path, Object.assign({ credentials: "same-origin" }, options || {}))
      .then(function (r) {
        return r.text().then(function (text) {
          var body = null;
          try { body = text ? JSON.parse(text) : null; } catch (e) { /* 非 JSON 响应 */ }
          if (!r.ok) {
            var detail = body && (body.message || body.error) ? (body.message || body.error) : text;
            throw new Error("HTTP " + r.status + (detail ? "：" + detail : ""));
          }
          return body;
        });
      });
  }

  function postJson(path, payload) {
    return request(path, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload)
    });
  }

  // —— 按设置初始化：覆盖勾选框取设置页的默认值 ——
  request("/api/plugins/smart-tag/settings")
    .then(function (settings) {
      if (settings && typeof settings.overwriteExisting === "boolean") {
        $("singleOverwrite").checked = settings.overwriteExisting;
        $("batchOverwrite").checked = settings.overwriteExisting;
      }
    })
    .catch(function () { /* 取不到设置时保持页面默认（不覆盖） */ });

  // —— 单件打标签 ——
  var singleButton = $("singleButton");
  singleButton.addEventListener("click", function () {
    var id = $("singleId").value.trim();
    var status = $("singleStatus");
    var tagsBox = $("singleTags");
    tagsBox.innerHTML = "";
    if (!/^\d+$/.test(id)) {
      status.textContent = "请输入数字作品 id。";
      return;
    }
    singleButton.disabled = true;
    status.textContent = "打标签中…";
    postJson("/api/plugins/smart-tag/artworks/" + id + "/tag",
        { overwrite: $("singleOverwrite").checked })
      .then(function (result) {
        status.textContent = "完成：" + (result.summary || "")
          + "（置信度 " + result.confidence + "）";
        (result.tags || []).forEach(function (tag) {
          var chip = document.createElement("span");
          chip.className = "smart-tag-chip";
          chip.textContent = tag.displayName + (tag.source === "manual" ? "（人工）" : "");
          tagsBox.appendChild(chip);
        });
      })
      .catch(function (e) {
        status.textContent = "打标签失败：" + e.message;
      })
      .finally(function () { singleButton.disabled = false; });
  });

  // —— 批量任务 ——
  var pollTimer = null;

  function showJob(job) {
    var total = (job.artworkIds || []).length;
    var done = Math.min(job.nextIndex || 0, total);
    $("batchStatus").textContent = "任务 " + job.jobId + "：" + job.status
      + "，进度 " + done + " / " + total
      + (job.error ? "，原因：" + job.error : "");
    return job.status;
  }

  function pollJob(jobId) {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
    var tick = function () {
      request("/api/plugins/smart-tag/jobs/" + encodeURIComponent(jobId))
        .then(function (job) {
          var status = showJob(job);
          if (status !== "running" && pollTimer) {
            clearInterval(pollTimer);
            pollTimer = null;
          }
        })
        .catch(function (e) {
          $("batchStatus").textContent = "查询进度失败：" + e.message;
          if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
        });
    };
    tick();
    pollTimer = setInterval(tick, 2000);
  }

  $("batchButton").addEventListener("click", function () {
    var ids = $("batchIds").value.split(/[\s,，]+/)
      .map(function (s) { return s.trim(); })
      .filter(function (s) { return /^\d+$/.test(s); })
      .map(Number);
    if (!ids.length) {
      $("batchStatus").textContent = "请输入至少一个数字作品 id。";
      return;
    }
    $("batchStatus").textContent = "启动批量任务…";
    postJson("/api/plugins/smart-tag/jobs",
        { artworkIds: ids, overwrite: $("batchOverwrite").checked })
      .then(function (accepted) {
        $("jobId").value = accepted.jobId;
        pollJob(accepted.jobId);
      })
      .catch(function (e) {
        $("batchStatus").textContent = "启动失败：" + e.message;
      });
  });

  $("jobQueryButton").addEventListener("click", function () {
    var jobId = $("jobId").value.trim();
    if (jobId) pollJob(jobId);
  });

  $("jobResumeButton").addEventListener("click", function () {
    var jobId = $("jobId").value.trim();
    if (!jobId) return;
    $("batchStatus").textContent = "恢复任务…";
    postJson("/api/plugins/smart-tag/jobs/" + encodeURIComponent(jobId) + "/resume", {})
      .then(function () { pollJob(jobId); })
      .catch(function (e) {
        $("batchStatus").textContent = "恢复失败：" + e.message;
      });
  });

  // —— 智能收藏夹 ——
  $("filterButton").addEventListener("click", function () {
    var params = new URLSearchParams();
    if ($("filterAll").value.trim()) params.set("tags", $("filterAll").value.trim());
    if ($("filterAny").value.trim()) params.set("anyTags", $("filterAny").value.trim());
    if ($("filterNot").value.trim()) params.set("notTags", $("filterNot").value.trim());
    if ($("filterAuthor").value.trim()) params.set("authorNames", $("filterAuthor").value.trim());
    params.set("ai", $("filterAi").value);
    params.set("size", "20");
    var status = $("filterStatus");
    var list = $("filterList");
    status.textContent = "筛选中…";
    list.innerHTML = "";
    request("/api/plugins/smart-tag/collections/search?" + params.toString())
      .then(function (page) {
        status.textContent = "共 " + page.totalElements + " 件";
        (page.content || []).forEach(function (work) {
          var li = document.createElement("li");
          li.textContent = "作品 " + work.workId + "（" + work.workType + "）";
          list.appendChild(li);
          request("/api/plugins/smart-tag/tags?artworkId=" + work.workId)
            .then(function (tags) {
              if (tags && tags.length) {
                li.textContent += " — " + tags.map(function (t) {
                  return t.displayName;
                }).join("、");
              }
            })
            .catch(function () { /* 标签补显失败不影响列表 */ });
        });
      })
      .catch(function (e) {
        status.textContent = "筛选失败：" + e.message;
      });
  });
})();
