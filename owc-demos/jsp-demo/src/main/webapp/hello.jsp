<%@ page contentType="text/html;charset=UTF-8" %>
<%
    String name = request.getParameter("name");
    if (name == null || name.isEmpty()) {
        name = "world";
    }
    Object from = request.getAttribute("from");
%>
<!doctype html>
<html>
<head><meta charset="utf-8"><title>OWC jsp-demo :: hello</title></head>
<body>
<h1>Hello, <b><%= name %></b>!</h1>
<p>EL: param.name = ${param.name} | empty param.name = ${empty param.name} | 1 + 2 = ${1 + 2}</p>
<p>from (request attribute) = <%= from == null ? "(none)" : from %>; EL from = ${from}</p>
<p><a href="index.jsp">← back</a></p>
<p style="color:#666;font-size:12px">OWC 演示应用 · 作者 / 维护者：OpenWeb Container Project</p>
</body>
</html>
