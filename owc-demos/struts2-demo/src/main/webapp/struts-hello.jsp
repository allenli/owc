<%@ page contentType="text/html;charset=UTF-8" %>
<!doctype html>
<html>
<head><meta charset="utf-8"><title>OWC struts2-demo :: JSP result</title></head>
<body>
<h1>OWC struts2-demo — JSP result（Struts 7 dispatcher）</h1>
<p>message: <%= request.getAttribute("message") %></p>
<p>name: <%= request.getAttribute("name") %> | from: <%= request.getAttribute("from") %></p>
<p>EL: message=${message} | name=${name} | 1+2=${1 + 2}</p>
<ul>
  <li><a href="api/hello?name=OWC">api/hello?name=OWC</a> — Struts JSON result</li>
  <li><a href="hello?name=OWC">hello?name=OWC</a> — Struts dispatcher result → 本 JSP</li>
</ul>
<p><a href="struts-hello.jsp">struts-hello.jsp</a>（直接访问）</p>
<p style="color:#666;font-size:12px">OWC 演示应用 · 作者 / 维护者：OpenWeb Container Project</p>
</body>
</html>
