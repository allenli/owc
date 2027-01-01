package owctest.web;

/** 不 override doGet（真正继承父类方法）→ 应沿用父类方法上的 @RolesAllowed("admin")。 */
public class RolesInheritNoOverrideChildServlet extends RolesInheritDenyBaseServlet {
}
