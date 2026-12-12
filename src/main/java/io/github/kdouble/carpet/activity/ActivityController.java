package io.github.kdouble.carpet.activity;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 管理台的实时观测接口：在途请求（画流向动画）+ 最近结束的请求（列表）。
 *
 * <p>路径在 {@code /api/admin/**} 下，所以自动继承「只允许本机 + Origin 校验」的边界。
 * 数据全在内存里，读一次是微秒级，前端 0.8 秒轮询一次完全够用。
 */
@RestController
@RequestMapping("/api/admin/activity")
public class ActivityController {

  private final ActivityTracker tracker;

  public ActivityController(ActivityTracker tracker) {
    this.tracker = tracker;
  }

  @GetMapping
  public ActivityTracker.Snapshot snapshot(@RequestParam(name = "limit", defaultValue = "20") int limit) {
    return tracker.snapshot(Math.min(Math.max(limit, 1), 50));
  }
}
