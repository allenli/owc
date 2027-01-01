<%@ page contentType="text/html;charset=UTF-8" %>
<!doctype html>
<html>
<head><meta charset="utf-8"><title>OWC jsp-demo :: include</title></head>
<body>
<h1>编译期静态 include（&lt;%@ include file="frag.jspf" %&gt;）</h1>
<p>下面是 include 进来的片段（frag.jspf），参数 who=${param.who}：</p>
<div style="border:1px solid #888;padding:8px;">
<%@ include file="frag.jspf" %>
</div>
<p><a href="index.jsp">← back</a></p>
</body>
</html>
