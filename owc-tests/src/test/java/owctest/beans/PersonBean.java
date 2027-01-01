package owctest.beans;

/**
 * OWC JSP P2 集成测试用 JavaBean：<jsp:useBean>/<jsp:setProperty>/<jsp:getProperty> 的类型转换与内省。
 */
public class PersonBean {

    private String name;
    private int age;
    private boolean active;
    private double score;
    private String note;
    private char grade;
    private long id;

    public PersonBean() {
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public int getAge() {
        return age;
    }

    public void setAge(int age) {
        this.age = age;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }

    public double getScore() {
        return score;
    }

    public void setScore(double score) {
        this.score = score;
    }

    public String getNote() {
        return note;
    }

    public void setNote(String note) {
        this.note = note;
    }

    public char getGrade() {
        return grade;
    }

    public void setGrade(char grade) {
        this.grade = grade;
    }

    public long getId() {
        return id;
    }

    public void setId(long id) {
        this.id = id;
    }

    /** 只读计算属性（getter 无 setter）。 */
    public String getDisplay() {
        return name + ":" + age;
    }

    /** getter 返回 null：<jsp:getProperty> 应输出空串。 */
    public String getNullValue() {
        return null;
    }
}
