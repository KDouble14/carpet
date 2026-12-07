package io.github.kdouble.carpet.gateway;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * 管理台（Vue SPA）的入口。
 * <p>前端产物在 {@code src/main/resources/static/admin/}，由 {@code web/} 里的 Vite 工程构建而来。
 * 这里只做三件事：{@code /admin} 补斜杠、深层路径回落到 {@code index.html}、静态资源本身交给
 * Spring 的 ResourceHandler（路径里带点的一律不拦，交给静态资源处理）。
 * <p>注意：管理台和 {@code /api/admin/**} 一样只认本机访问，跨机访问在 {@code AccessFilter} 里就被拦掉了。
 */
@Controller
public class AdminUiController {

  @GetMapping({"/admin", "/admin/", "/admin/{path:[^.]*}"})
  public String index() {
    return "forward:/admin/index.html";
  }
}
