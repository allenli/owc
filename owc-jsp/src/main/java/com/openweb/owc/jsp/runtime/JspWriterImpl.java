package com.openweb.owc.jsp.runtime;

import java.io.IOException;
import java.io.Writer;

import jakarta.servlet.jsp.JspWriter;

/**
 * {@link JspWriter} 实现：带缓冲的页面输出（包装 {@code response.getWriter()}）。
 *
 * <p>taglib 模式（{@code jsp.taglib.enabled=true}）下 JSP 的 {@code out} 是本实现；
 * 0.8.x 旧模式仍用 {@code java.io.PrintWriter}。</p>
 */
public class JspWriterImpl extends JspWriter {

    private final Writer out;
    private final StringBuilder buffer = new StringBuilder();
    private boolean contentFlushed;
    private boolean closed;
    /** {@code buffer="none"}（bufferSize==0）下是否已有内容直写下层（JspWriter.clear() → ISE）。 */
    private boolean unbufferedWritten;
    /** 已提交（如 include 内 forward）之后丢弃页面剩余输出（Servlet 规范：forward 后响应已提交）。 */
    private boolean suppressed;

    public JspWriterImpl(Writer out, int bufferSize, boolean autoFlush) {
        // JSP 3.1 JspWriter：bufferSize==0 表示不缓冲（page buffer="none"）；负数/未指定仍按默认 8192。
        super(bufferSize == 0 ? 0 : (bufferSize < 0 ? 8192 : bufferSize), autoFlush);
        this.out = out;
    }

    private void ensureOpen() throws IOException {
        if (closed) {
            throw new IOException("JspWriter is closed");
        }
    }

    /** 丢弃缓冲并静默忽略后续写入（用于 include 内的 forward 已提交响应后，包括页剩余输出）。 */
    public void discardAndSuppress() {
        buffer.setLength(0);
        suppressed = true;
    }

    private void overflowCheck() throws IOException {
        if (bufferSize != UNBOUNDED_BUFFER && buffer.length() > bufferSize) {
            if (autoFlush) {
                flushBuffer();
            } else {
                throw new IOException("JspWriter buffer overflow (autoFlush=false)");
            }
        }
    }

    @Override
    public void write(char[] cbuf, int off, int len) throws IOException {
        if (suppressed) {
            return;
        }
        ensureOpen();
        if (bufferSize == 0) {
            out.write(cbuf, off, len);
            unbufferedWritten = true;
            return;
        }
        buffer.append(cbuf, off, len);
        overflowCheck();
    }

    @Override
    public void write(String str, int off, int len) throws IOException {
        if (suppressed) {
            return;
        }
        ensureOpen();
        if (bufferSize == 0) {
            out.write(str, off, len);
            unbufferedWritten = true;
            return;
        }
        buffer.append(str, off, off + len);
        overflowCheck();
    }

    /** 把缓冲写到下层 writer（不 flush 下层）。 */
    public void flushBuffer() throws IOException {
        if (buffer.length() > 0) {
            out.write(buffer.toString());
            buffer.setLength(0);
            contentFlushed = true;
        }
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
        if (suppressed) {
            return;
        }
        ensureOpen();
        if (s == null) {
            s = "null";
        }
        if (bufferSize == 0) {
            out.write(s);
            unbufferedWritten = true;
            return;
        }
        buffer.append(s);
        overflowCheck();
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
        ensureOpen();
        // JSP 3.1 JspWriter.clear()：buffer="none" 且已有输出 → IllegalStateException
        // （<jsp:forward>/PageContext.forward 以 clear() 判定未缓冲写后不可 forward；TCK
        // unbufferedWriteForwardTest）。
        if (bufferSize == 0 && unbufferedWritten) {
            throw new IllegalStateException("Cannot clear buffer: page output is unbuffered and has already "
                    + "been written");
        }
        if (contentFlushed) {
            throw new IOException("Cannot clear buffer: some content was already flushed");
        }
        buffer.setLength(0);
    }

    @Override
    public void clearBuffer() throws IOException {
        ensureOpen();
        buffer.setLength(0);
    }

    @Override
    public void flush() throws IOException {
        if (suppressed) {
            return;
        }
        ensureOpen();
        flushBuffer();
        out.flush();
    }

    @Override
    public void close() throws IOException {
        if (suppressed) {
            closed = true;
            return;
        }
        if (!closed) {
            flushBuffer();
            // JspWriter.close() 需把缓冲送到下层并 flush（提交响应），之后 write/flush 才按已关闭处理。
            out.flush();
            closed = true;
        }
    }

    @Override
    public int getRemaining() {
        if (bufferSize == UNBOUNDED_BUFFER) {
            return Integer.MAX_VALUE;
        }
        return Math.max(0, bufferSize - buffer.length());
    }

    public boolean isClosed() {
        return closed;
    }
}
