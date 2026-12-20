/* 智能标签页面脚本：只调本插件自己的管理端 API（/api/plugins/smart-tag/**）。
 * 单件打标签、批量任务（启动 / 查进度 / 恢复 / 取消）、智能收藏夹筛选都在本页完成。
 * 文案走宿主 i18n（namespace smart-tag），取不到时用页面内置中文兜底。
 * 每个区块用请求序号防竞争：迟到的旧响应不覆盖新结果、不停掉新轮询。 */
(function () {
  "use strict";

  function $(id) { return document.getElementById(id); }

  var i18n = null;
  function t(key, fallback, vars) {
    if (i18n && i18n.t) {
      return i18n.t(key, fallback, vars);
    }
    var text = fallback;
    if (vars) {
      Object.keys(vars).forEach(function (name) {
        text = text.replace("{" + name + "}", String(vars[name]));
      });
    }
    return text;
  }
  if (window.PixivI18n && window.PixivI18n.create) {
    window.PixivI18n.create({ namespaces: ["smart-tag"] })
      .then(function (client) {
        i18n = client;
        if (client.apply) { client.apply(document); }
      })
      .catch(function () { /* i18n 不可用时保持内置文案 */ });
  }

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
  // 只对用户尚未操作过的字段应用初始化值：迟到的设置响应不能把用户
  // 已取消勾选的覆盖选项重新勾上。
  var overwriteTouched = { singleOverwrite: false, batchOverwrite: false };
  ["singleOverwrite", "batchOverwrite"].forEach(function (id) {
    $(id).addEventListener("change", function () { overwriteTouched[id] = true; });
  });
  request("/api/plugins/smart-tag/settings")
    .then(function (settings) {
      if (settings && typeof settings.overwriteExisting === "boolean") {
        if (!overwriteTouched.singleOverwrite) {
          $("singleOverwrite").checked = settings.overwriteExisting;
        }
        if (!overwriteTouched.batchOverwrite) {
          $("batchOverwrite").checked = settings.overwriteExisting;
        }
      }
    })
    .catch(function () { /* 取不到设置时保持页面默认（不覆盖） */ });

  // —— 标签词表：给筛选框提供显示名 / 原始名称候选 ——
  var knownTagNames = Object.create(null);
  request("/api/plugins/smart-tag/tags/vocabulary")
    .then(function (tags) {
      var list = $("smartTagVocabulary");
      (tags || []).forEach(function (tag) {
        [tag.displayName, tag.normalizedName].forEach(function (name) {
          if (name) {
            knownTagNames[name] = true;
            var option = document.createElement("option");
            option.value = name;
            list.appendChild(option);
          }
        });
      });
    })
    .catch(function () { /* 候选缺失不影响手填筛选 */ });

  // —— 单件打标签 ——
  var singleButton = $("singleButton");
  var singleSeq = 0;
  singleButton.addEventListener("click", function () {
    var id = $("singleId").value.trim();
    var status = $("singleStatus");
    var tagsBox = $("singleTags");
    tagsBox.innerHTML = "";
    if (!/^[1-9]\d*$/.test(id)) {
      status.textContent = t("page.msg.bad-id", "请输入正整数作品 id。");
      return;
    }
    var seq = ++singleSeq;
    singleButton.disabled = true;
    status.textContent = t("page.msg.tagging", "打标签中…");
    postJson("/api/plugins/smart-tag/artworks/" + id + "/tag",
        { overwrite: $("singleOverwrite").checked })
      .then(function (result) {
        if (seq !== singleSeq) { return; }
        status.textContent = t("page.msg.done", "完成") + "：" + (result.summary || "")
          + "（" + t("page.msg.confidence", "置信度") + " " + result.confidence + "）";
        (result.tags || []).forEach(function (tag) {
          var chip = document.createElement("span");
          chip.className = "smart-tag-chip";
          chip.textContent = tag.displayName
            + (tag.source === "manual" ? "（" + t("page.msg.manual", "人工") + "）" : "");
          tagsBox.appendChild(chip);
        });
      })
      .catch(function (e) {
        if (seq !== singleSeq) { return; }
        status.textContent = t("page.msg.tag-failed", "打标签失败") + "：" + e.message;
      })
      .finally(function () {
        if (seq === singleSeq) { singleButton.disabled = false; }
      });
  });

  // —— 批量任务 ——
  var pollTimer = null;
  // 启动 / 恢复 / 取消 / 查询共享同一请求代次：迟到的旧响应不覆盖
  // 当前展示的任务；同一任务的轮询不并发，旧响应不回退进度。
  var jobSeq = 0;

  var JOB_ERROR_TEXT = {
    "smart-tag.cancelled": ["page.msg.err-cancelled", "已取消，可恢复继续"],
    "smart-tag.interrupted": ["page.msg.err-interrupted",
      "任务已中断（无执行者），恢复可能再次调用模型并产生费用"],
    "smart-tag.result-uncertain": ["page.msg.err-uncertain",
      "推理已执行但结果未保存，恢复重试可能再次调用模型并产生费用"],
    "smart-tag.config-changed": ["page.msg.err-config-changed",
      "AI 配置已变化，任务暂停"],
    "smart-tag.config-unverifiable": ["page.msg.err-config-unverifiable",
      "AI 配置不可验证，任务暂停"],
    "smart-tag.disabled": ["page.msg.err-disabled", "智能标签已关闭，任务暂停"],
    "smart-tag.plugin-stopping": ["page.msg.err-stopping", "插件停止，任务暂停"],
    "smart-tag.queue-full": ["page.msg.err-queue-full", "队列已满，任务暂停"],
    "smart-tag.ai-failed": ["page.msg.err-ai-failed", "AI 调用失败"],
    "smart-tag.checkpoint-failed": ["page.msg.err-checkpoint", "检查点写入失败"]
  };

  function jobErrorText(code) {
    var entry = JOB_ERROR_TEXT[code];
    return entry ? t(entry[0], entry[1]) : code;
  }

  function showJob(job) {
    var total = (job.artworkIds || []).length;
    var done = Math.min(job.nextIndex || 0, total);
    $("batchStatus").textContent = t("page.msg.job", "任务") + " " + job.jobId
      + "：" + job.status
      + "，" + t("page.msg.progress", "进度") + " " + done + " / " + total
      + (job.error ? "，" + t("page.msg.reason", "原因") + "："
          + jobErrorText(job.error) : "");
    return job.status;
  }

  function stopPolling() {
    if (pollTimer) { clearInterval(pollTimer); pollTimer = null; }
  }

  function pollJob(jobId, seq) {
    stopPolling();
    var inFlight = false;
    var tick = function () {
      if (inFlight) { return; }
      inFlight = true;
      request("/api/plugins/smart-tag/jobs/" + encodeURIComponent(jobId))
        .then(function (job) {
          if (seq !== jobSeq) { return; }
          if (showJob(job) !== "running") { stopPolling(); }
        })
        .catch(function (e) {
          if (seq !== jobSeq) { return; }
          $("batchStatus").textContent =
            t("page.msg.query-failed", "查询进度失败") + "：" + e.message;
          stopPolling();
        })
        .finally(function () { inFlight = false; });
    };
    tick();
    pollTimer = setInterval(tick, 2000);
  }

  var batchButton = $("batchButton");
  batchButton.addEventListener("click", function () {
    var tokens = $("batchIds").value.split(/[\s,，]+/)
      .map(function (s) { return s.trim(); })
      .filter(function (s) { return s.length > 0; });
    var invalid = tokens.filter(function (s) { return !/^[1-9]\d*$/.test(s); });
    if (invalid.length) {
      // 整批校验：非法项不静默丢弃，整批不提交并指出问题项。
      $("batchStatus").textContent =
        t("page.msg.bad-batch", "以下内容不是正整数作品 id，整批未提交")
        + "：" + invalid.join(", ");
      return;
    }
    if (!tokens.length) {
      $("batchStatus").textContent = t("page.msg.empty-batch", "请输入至少一个作品 id。");
      return;
    }
    batchButton.disabled = true;
    var seq = ++jobSeq;
    $("batchStatus").textContent = t("page.msg.starting", "启动批量任务…");
    postJson("/api/plugins/smart-tag/jobs",
        { artworkIds: tokens.map(Number), overwrite: $("batchOverwrite").checked })
      .then(function (accepted) {
        if (seq !== jobSeq) { return; }
        $("jobId").value = accepted.jobId;
        pollJob(accepted.jobId, seq);
      })
      .catch(function (e) {
        if (seq !== jobSeq) { return; }
        $("batchStatus").textContent =
          t("page.msg.start-failed", "启动失败") + "：" + e.message;
      })
      .finally(function () { batchButton.disabled = false; });
  });

  $("jobQueryButton").addEventListener("click", function () {
    var jobId = $("jobId").value.trim();
    if (jobId) pollJob(jobId, ++jobSeq);
  });

  var resumeButton = $("jobResumeButton");
  resumeButton.addEventListener("click", function () {
    var jobId = $("jobId").value.trim();
    if (!jobId) return;
    resumeButton.disabled = true;
    var seq = ++jobSeq;
    $("batchStatus").textContent = t("page.msg.resuming", "恢复任务…");
    postJson("/api/plugins/smart-tag/jobs/" + encodeURIComponent(jobId) + "/resume", {})
      .then(function () { if (seq === jobSeq) { pollJob(jobId, seq); } })
      .catch(function (e) {
        if (seq !== jobSeq) { return; }
        $("batchStatus").textContent =
          t("page.msg.resume-failed", "恢复失败") + "：" + e.message;
      })
      .finally(function () { resumeButton.disabled = false; });
  });

  var cancelButton = $("jobCancelButton");
  cancelButton.addEventListener("click", function () {
    var jobId = $("jobId").value.trim();
    if (!jobId) return;
    cancelButton.disabled = true;
    var seq = ++jobSeq;
    $("batchStatus").textContent = t("page.msg.cancelling", "取消任务…");
    postJson("/api/plugins/smart-tag/jobs/" + encodeURIComponent(jobId) + "/cancel", {})
      .then(function () { if (seq === jobSeq) { pollJob(jobId, seq); } })
      .catch(function (e) {
        if (seq !== jobSeq) { return; }
        $("batchStatus").textContent =
          t("page.msg.cancel-failed", "取消失败") + "：" + e.message;
      })
      .finally(function () { cancelButton.disabled = false; });
  });

  // —— 智能收藏夹 ——
  var filterSeq = 0;
  var filterPage = 0;
  var filterTotalPages = 0;
  var filterButton = $("filterButton");
  var prevButton = $("filterPrev");
  var nextButton = $("filterNext");

  // 筛选输入拆词：整体是已知词表名（含逗号的标签）时不拆，
  // 每词 URL 编码后逗号连接，含逗号标签名也可达。
  function encodeTagFilter(value) {
    var trimmed = value.trim();
    if (!trimmed) { return ""; }
    var tokens = knownTagNames[trimmed]
      ? [trimmed]
      : trimmed.split(",").map(function (s) { return s.trim(); })
          .filter(function (s) { return s; });
    return tokens.map(encodeURIComponent).join(",");
  }

  function runFilter(page) {
    var params = new URLSearchParams();
    if ($("filterAll").value.trim()) params.set("tags", encodeTagFilter($("filterAll").value));
    if ($("filterAny").value.trim()) params.set("anyTags", encodeTagFilter($("filterAny").value));
    if ($("filterNot").value.trim()) params.set("notTags", encodeTagFilter($("filterNot").value));
    if ($("filterAuthor").value.trim()) params.set("authorNames", $("filterAuthor").value.trim());
    params.set("ai", $("filterAi").value);
    params.set("page", String(page));
    params.set("size", "20");
    var status = $("filterStatus");
    var list = $("filterList");
    var seq = ++filterSeq;
    filterButton.disabled = true;
    prevButton.disabled = true;
    nextButton.disabled = true;
    status.textContent = t("page.msg.filtering", "筛选中…");
    list.innerHTML = "";
    request("/api/plugins/smart-tag/collections/search?" + params.toString())
      .then(function (result) {
        if (seq !== filterSeq) { return; }
        filterPage = result.page || 0;
        filterTotalPages = result.totalPages || 0;
        status.textContent = t("page.msg.total", "共 {total} 件，第 {page} / {pages} 页", {
          total: result.totalElements,
          page: filterTotalPages === 0 ? 0 : filterPage + 1,
          pages: filterTotalPages
        });
        (result.content || []).forEach(function (work) {
          var li = document.createElement("li");
          li.textContent = t("page.msg.work", "作品") + " " + work.workId
            + "（" + work.workType + "）";
          list.appendChild(li);
          request("/api/plugins/smart-tag/tags?artworkId=" + work.workId)
            .then(function (tags) {
              if (seq !== filterSeq) { return; }
              if (tags && tags.length) {
                li.textContent += " — " + tags.map(function (tag) {
                  return tag.displayName;
                }).join("、");
              }
            })
            .catch(function () { /* 标签补显失败不影响列表 */ });
        });
      })
      .catch(function (e) {
        if (seq !== filterSeq) { return; }
        status.textContent = t("page.msg.filter-failed", "筛选失败") + "：" + e.message;
      })
      .finally(function () {
        if (seq !== filterSeq) { return; }
        filterButton.disabled = false;
        prevButton.disabled = filterPage <= 0;
        nextButton.disabled = filterPage + 1 >= filterTotalPages;
      });
  }

  filterButton.addEventListener("click", function () { runFilter(0); });
  prevButton.addEventListener("click", function () {
    if (filterPage > 0) runFilter(filterPage - 1);
  });
  nextButton.addEventListener("click", function () {
    if (filterPage + 1 < filterTotalPages) runFilter(filterPage + 1);
  });
})();
