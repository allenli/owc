package com.openweb.owc.demos.springmvc;

import java.time.Instant;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Spring MVC 7 演示：@Controller 返回逻辑视图名 "page" → InternalResourceViewResolver
 * （prefix="/" suffix=".jsp"）→ forward 到 /page.jsp（由 OWC JspServlet 渲染）。
 */
@Controller
public class PageController {

    @GetMapping("/page")
    public String page(Model model) {
        model.addAttribute("message", "Hello from Spring MVC view (JSP)");
        model.addAttribute("when", Instant.now().toString());
        model.addAttribute("from", "springmvc-page-controller");
        return "page";
    }
}
