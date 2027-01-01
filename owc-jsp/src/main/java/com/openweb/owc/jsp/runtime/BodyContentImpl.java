package com.openweb.owc.jsp.runtime;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.io.Writer;

import jakarta.servlet.jsp.JspWriter;
import jakarta.servlet.jsp.tagext.BodyContent;

/**
 * {@link BodyContent} 实现：把标签体输出捕获到内存缓冲（供 {@code BodyTag}/{@code SimpleTag} 使用）。
 *
 * <p>受 {@code jsp.taglib.max-body-bytes} 限额保护（超限抛 IOException → 500），避免大输出 OOM。</p>
 */
public class BodyContentImpl extends BodyContent {

    private final StringBuilder buffer = new StringBuilder();
    private final int maxBytes;

    public BodyContentImpl(JspWriter enclosingWriter, int maxBytes) {
        super(enclosingWriter);
        this.maxBytes = maxBytes <= 0 ? 8 * 1024 * 1024 : maxBytes;
    }

    private void append(String s) throws IOException {
        if (buffer.length() + s.length() > maxBytes) {
            throw new IOException("Tag body content exceeds limit (" + maxBytes + " bytes)");
        }
        buffer.append(s);
    }

    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        append(new String(cbuf, off, len));
    }

    @Override
    public void write(String s, int off, int len) throws IOException {
        append(s.substring(off, off + len));
    }

    @Override
    public void newLine() throws IOException {
        println();
    }

    @Override
    public void print(boolean b) throws IOException {
        print(String.valueOf(b));
    }

    @Override
    public void print(char c) throws IOException {
        print(String.valueOf(c));
    }

    @Override
    public void print(int i) throws IOException {
        print(String.valueOf(i));
    }

    @Override
    public void print(long l) throws IOException {
        print(String.valueOf(l));
    }

    @Override
    public void print(float f) throws IOException {
        print(String.valueOf(f));
    }

    @Override
    public void print(double d) throws IOException {
        print(String.valueOf(d));
    }

    @Override
    public void print(char[] s) throws IOException {
        print(new String(s));
    }

    @Override
    public void print(String s) throws IOException {
        if (s == null) {
            s = "null";
        }
        append(s);
    }

    @Override
    public void print(Object obj) throws IOException {
        print(String.valueOf(obj));
    }

    @Override
    public void println() throws IOException {
        print(System.lineSeparator());
    }

    @Override
    public void println(boolean x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(char x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(int x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(long x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(float x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(double x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(char[] x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(String x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void println(Object x) throws IOException {
        print(x);
        println();
    }

    @Override
    public void clear() throws IOException {
        buffer.setLength(0);
    }

    @Override
    public void clearBuffer() throws IOException {
        buffer.setLength(0);
    }

    @Override
    public void flush() throws IOException {
        throw new IOException("BodyContent.flush() is not allowed");
    }

    @Override
    public void close() throws IOException {
        // BodyContent 不关闭下层；内容保留在缓冲里（由 writeOut/getString 读取）
    }

    @Override
    public int getRemaining() {
        return Math.max(0, maxBytes - buffer.length());
    }

    @Override
    public void clearBody() {
        buffer.setLength(0);
    }

    @Override
    public Reader getReader() {
        return new StringReader(buffer.toString());
    }

    @Override
    public String getString() {
        return buffer.toString();
    }

    @Override
    public void writeOut(Writer writer) throws IOException {
        writer.write(buffer.toString());
    }

    public int length() {
        return buffer.length();
    }
}
