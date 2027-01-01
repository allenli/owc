<%@ page contentType="text/html;charset=UTF-8" %>
<!doctype html>
<html>
<head><meta charset="utf-8"><title>OWC jsp-demo</title></head>
<body>
<h1>OWC jsp-demo</h1>
<p>JSP 演示（OWC 自研 JspServlet：翻译 → JDK javac 编译 → 执行；ELF/脚本子集）。部署为 <code>jsp-demo.war</code> → 上下文 <code><%= request.getContextPath() %></code>。</p>
<ul>
  <li><a href="hello.jsp?name=OWC">hello.jsp?name=OWC</a> — scriptlet + 表达式 + EL</li>
  <li><a href="loop.jsp">loop.jsp</a> — scriptlet 循环生成列表</li>
  <li><a href="include.jsp?who=OWC">include.jsp?who=OWC</a> — 编译期静态 include</li>
  <li><a href="forward?name=OWC">/forward?name=OWC</a> — Servlet 设置属性后 forward 到 hello.jsp</li>
</ul>
<p>contextPath=<%= request.getContextPath() %> | EL: 1 + 2 = ${1 + 2}</p>
<p style="color:#666;font-size:12px">OWC 演示应用 · 作者 / 维护者：OpenWeb Container Project</p>
</body>
</html>
