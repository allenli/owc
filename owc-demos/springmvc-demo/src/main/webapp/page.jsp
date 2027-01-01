<%@ page contentType="text/html;charset=UTF-8" %>
<!doctype html>
<html>
<head><meta charset="utf-8"><title>OWC springmvc-demo :: JSP view</title></head>
<body>
<h1>OWC springmvc-demo — Spring MVC JSP view</h1>
<p>message: <%= request.getAttribute("message") %></p>
<p>EL: message=${message} | when=${when} | from=${from} | 1+2=${1 + 2}</p>
<ul>
  <li><a href="api/hello?name=OWC">api/hello?name=OWC</a> — @RestController JSON</li>
  <li><a href="api/hello/OWC">api/hello/OWC</a> — @PathVariable JSON</li>
  <li><a href="api/time">api/time</a> — JSON</li>
  <li><a href="page">page</a> — @Controller → JSP view</li>
</ul>
<p style="color:#666;font-size:12px">OWC 演示应用 · 作者 / 维护者：OpenWeb Container Project</p>
</body>
</html>
