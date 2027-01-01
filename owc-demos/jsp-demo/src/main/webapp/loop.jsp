<%@ page contentType="text/html;charset=UTF-8" %>
<!doctype html>
<html>
<head><meta charset="utf-8"><title>OWC jsp-demo :: loop</title></head>
<body>
<h1>Scriptlet 循环</h1>
<ul>
<% for (int i = 1; i <= 5; i++) { %>
  <li>item <%= i %> — square = <%= i * i %></li>
<% } %>
</ul>
<p>共 <strong>5</strong> 项（由 JSP scriptlet 生成）。</p>
<p><a href="index.jsp">← back</a></p>
</body>
</html>
