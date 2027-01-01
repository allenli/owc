package com.openweb.owc.examples;

import java.io.IOException;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 示例异步 Servlet：startAsync → 后台线程写响应并 complete（带超时保护）。
 */
public class AsyncHelloServlet extends HttpServlet {

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        AsyncContext async = req.startAsync();
        async.setTimeout(5000);
        async.addListener(new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
            }

            @Override
            public void onTimeout(AsyncEvent event) throws IOException {
                event.getSuppliedResponse().setContentType("text/plain;charset=UTF-8");
                event.getSuppliedResponse().getWriter().write("async timeout");
                event.getAsyncContext().complete();
            }

            @Override
            public void onError(AsyncEvent event) {
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
            }
        });
        String value = req.getParameter("value");
        async.start(() -> {
            try {
                Thread.sleep(30);
                resp.setContentType("text/plain;charset=UTF-8");
                resp.getWriter().write("async hello: " + (value == null ? "world" : value));
                async.complete();
            } catch (Exception e) {
                async.complete();
            }
        });
    }
}
