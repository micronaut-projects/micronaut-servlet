package io.micronaut.servlet.engine.dev

import jakarta.servlet.FilterChain
import jakarta.servlet.ServletOutputStream
import jakarta.servlet.WriteListener
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import jakarta.servlet.http.HttpServletResponseWrapper
import spock.lang.Specification
import spock.lang.Unroll

import java.nio.charset.Charset
import java.nio.charset.StandardCharsets

/**
 * What the LiveReload filter does with a response, against a response that records what reaches it.
 */
class DevelopmentLiveReloadFilterSpec extends Specification {

    static final String TAG = '<script src="/livereload.js"></script>'
    static final String PAGE = '<html><body><p>hi</p></body></html>'
    static final String WITH_SCRIPT = PAGE.replace('</body>', TAG + '</body>')

    DevelopmentLiveReloadFilter filter = new DevelopmentLiveReloadFilter({ TAG.getBytes(StandardCharsets.US_ASCII) })

    void "a HEAD request passes the response it was given down the chain"() {
        given:
        def fake = new FakeResponse()
        def response = servletResponse(fake)
        HttpServletResponse received = null

        when:
        filter.doFilter(servletRequest(method), response, { req, res -> received = res } as FilterChain)

        then:
        received.is(response) == original
        original || received instanceof HttpServletResponseWrapper

        where:
        method | original
        'HEAD' | true
        'head' | true
        'GET'  | false
    }

    void "a filter without a tag passes the response it was given down the chain"() {
        given:
        def response = servletResponse(new FakeResponse())
        HttpServletResponse received = null

        when:
        new DevelopmentLiveReloadFilter({ null }).doFilter(servletRequest('GET'), response, { req, res -> received = res } as FilterChain)

        then:
        received.is(response)
    }

    void "a page written in two calls through a UTF-16 writer has one byte-order mark"() {
        given:
        def fake = new FakeResponse()
        String face = new String(Character.toChars(0x1F600))
        String page = '<html><body><p>' + face + '</p></body></html>'
        int split = page.indexOf(face) + 1

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html;charset=UTF-16')
            PrintWriter writer = res.writer
            // the second half of the pair comes with the second write
            writer.write(page.substring(0, split))
            writer.write(page.substring(split))
        }

        then:
        // the script cannot be found in a page that is not ASCII-compatible: sent as written
        fake.body.toByteArray() == page.getBytes(StandardCharsets.UTF_16)
        fake.contentType() == 'text/html;charset=UTF-16'
    }

    void "the writer keeps its charset until the response is reset"() {
        given:
        def fake = new FakeResponse()
        String page = PAGE.replace('hi', 'hé')
        String seen = null

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html;charset=UTF-8')
            PrintWriter writer = res.writer
            res.setCharacterEncoding('ISO-8859-1')
            res.setCharacterEncoding(StandardCharsets.UTF_16)
            res.setContentType('text/html;charset=UTF-16')
            res.setLocale(Locale.JAPAN)
            seen = res.characterEncoding
            writer.write(page)
        }

        then:
        seen == 'UTF-8'
        fake.contentType() == 'text/html;charset=UTF-8'
        fake.body.toByteArray() == page.replace('</body>', TAG + '</body>').getBytes(StandardCharsets.UTF_8)

        when: 'the type changes after the writer is taken'
        fake = new FakeResponse()
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html;charset=UTF-8')
            PrintWriter writer = res.writer
            res.setContentType('text/plain;charset=UTF-16')
            writer.write(page)
        }

        then: 'the type follows, the charset stays'
        fake.contentType() == 'text/plain;charset=UTF-8'
        fake.body.toByteArray() == page.getBytes(StandardCharsets.UTF_8)
    }

    void "a reset lets the application switch from the writer to the stream, and pick the charset again"() {
        given:
        def fake = new FakeResponse()
        String seen = null

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html;charset=UTF-8')
            res.writer.write('junk')
            res.reset()
            res.setContentType('text/html;charset=UTF-16')
            seen = res.characterEncoding
            ServletOutputStream out = res.outputStream
            out.write(PAGE.getBytes(StandardCharsets.US_ASCII))
        }

        then:
        seen == 'UTF-16'
        new String(fake.body.toByteArray(), StandardCharsets.US_ASCII) == WITH_SCRIPT
        fake.headers['Content-Length'] == [String.valueOf(WITH_SCRIPT.length())]
    }

    @Unroll
    void "a redirect #description"() {
        given:
        def fake = new FakeResponse()

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            res.outputStream.write(PAGE.getBytes(StandardCharsets.US_ASCII))
            redirect.call(res)
        }

        then:
        fake.redirects == [arguments]
        new String(fake.bodyAtRedirect, StandardCharsets.US_ASCII) == body
        // nothing is sent after the redirect
        new String(fake.body.toByteArray(), StandardCharsets.US_ASCII) == body

        where:
        description                               | redirect                                                     | arguments            | body
        'drops the page held back'                | { HttpServletResponse r -> r.sendRedirect('/to') }           | ['/to']              | ''
        'with a status drops the page'            | { HttpServletResponse r -> r.sendRedirect('/to', 301) }      | ['/to', 301]         | ''
        'that clears the buffer drops the page'   | { HttpServletResponse r -> r.sendRedirect('/to', true) }     | ['/to', true]        | ''
        'with a status that clears drops the page' | { HttpServletResponse r -> r.sendRedirect('/to', 307, true) } | ['/to', 307, true]   | ''
        'that keeps the buffer sends the page'    | { HttpServletResponse r -> r.sendRedirect('/to', false) }    | ['/to', false]       | PAGE
        'with a status that keeps sends the page' | { HttpServletResponse r -> r.sendRedirect('/to', 307, false) } | ['/to', 307, false] | PAGE
    }

    @Unroll
    void "a character the writer still waits on #description"() {
        given:
        def fake = new FakeResponse()
        String face = new String(Character.toChars(0x1F600))

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html;charset=UTF-8')
            PrintWriter writer = res.writer
            writer.write(PAGE)
            // a high surrogate whose low one never comes
            writer.write(face.substring(0, 1))
            end.call(res)
        }

        then:
        new String(fake.bodyAtRedirect, StandardCharsets.UTF_8) == body
        // nothing is sent after the error or the redirect
        new String(fake.body.toByteArray(), StandardCharsets.UTF_8) == body

        where:
        description                                       | end                                                       | body
        'is dropped with the page by an error'            | { HttpServletResponse r -> r.sendError(500) }             | ''
        'is dropped with the page by a redirect'          | { HttpServletResponse r -> r.sendRedirect('/to', true) }  | ''
        'is sent with the page before a redirect keeps it' | { HttpServletResponse r -> r.sendRedirect('/to', false) } | PAGE + '?'
    }

    void "a redirect that keeps a page larger than the container's buffer is sent before the page"() {
        given:
        def fake = new FakeResponse(bufferSize: 8192)
        String page = '<html><body>' + ('x' * 20_000) + '</body></html>'

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            res.outputStream.write(page.getBytes(StandardCharsets.US_ASCII))
            res.sendRedirect('/to', 307, false)
        }

        then: 'nothing was sent before the redirect set its status and location, and the page goes with it'
        fake.redirects == [['/to', 307, false]]
        fake.statusAtCommit == null
        new String(fake.bodyAtRedirect, StandardCharsets.US_ASCII) == page
    }

    void "a redirect that keeps a page exactly the size of the container's buffer is sent before the page"() {
        given:
        def fake = new FakeResponse(bufferSize: PAGE.length())

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            res.outputStream.write(PAGE.getBytes(StandardCharsets.US_ASCII))
            res.sendRedirect('/to', false)
        }

        then: 'the page did not fill the buffer, which would have sent it with a 200'
        fake.redirects == [['/to', false]]
        fake.statusAtCommit == null
        new String(fake.bodyAtRedirect, StandardCharsets.US_ASCII) == PAGE
    }

    void "a redirect that keeps a page the container's buffer cannot grow to hold is sent with it, its status and location first"() {
        given:
        def fake = new FakeResponse(bufferSize: 16, refuseResize: true)

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            res.outputStream.write(PAGE.getBytes(StandardCharsets.US_ASCII))
            res.sendRedirect(location, 307, false)
        }

        then: 'the redirect is sent by the filter, its status and location ahead of the page it keeps'
        fake.redirects.isEmpty()
        fake.statusAtCommit == 307
        fake.headers['Location'] == [sent]
        new String(fake.body.toByteArray(), StandardCharsets.US_ASCII) == PAGE
        fake.committed

        where:
        location | sent
        'to'     | '/pages/to'
        '#top'   | '/pages/page?id=7#top'
    }

    void "a redirect that keeps a page is refused as the container refuses it once the response is committed"() {
        given:
        def fake = new FakeResponse(bufferSize: 16)

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            res.outputStream.write(PAGE.getBytes(StandardCharsets.US_ASCII))
            fake.commit()
            res.sendRedirect('/to', 307, false)
        }

        then:
        thrown(IllegalStateException)
        fake.redirects.isEmpty()
        fake.headers['Location'] == null
    }

    void "the location of a redirect the filter sends is resolved as the container resolves it"() {
        expect:
        DevelopmentLiveReloadFilter.resolve(location, '/pages/page', query) == resolved

        where:
        location             | query  || resolved
        'to'                 | 'id=7' || '/pages/to'
        '../to?a=b'          | 'id=7' || '/to?a=b'
        '?page=2'            | 'id=7' || '/pages/page?page=2'
        '#top'               | 'id=7' || '/pages/page?id=7#top'
        '#top'               | null   || '/pages/page#top'
        ''                   | 'id=7' || '/pages/page?id=7'
        '/to'                | 'id=7' || '/to'
        '//other.host/to'    | 'id=7' || '//other.host/to'
        'https://host/to'    | 'id=7' || 'https://host/to'
        'not a uri'          | 'id=7' || 'not a uri'
    }

    void "a character the writer waits on is dropped with the buffer it was written to"() {
        given:
        def fake = new FakeResponse()
        String face = new String(Character.toChars(0x1F600))

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html;charset=UTF-8')
            PrintWriter writer = res.writer
            writer.write('<html><body>discarded')
            // a high surrogate whose low one never comes
            writer.write(face.substring(0, 1))
            res.resetBuffer()
            writer.write(PAGE)
        }

        then:
        new String(fake.body.toByteArray(), StandardCharsets.UTF_8) == WITH_SCRIPT
    }

    void "a page written through a UTF-16 writer after the buffer is reset starts with its byte-order mark"() {
        given:
        def fake = new FakeResponse()

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html;charset=UTF-16')
            PrintWriter writer = res.writer
            writer.write('<html><body>discarded')
            res.resetBuffer()
            writer.write(PAGE)
        }

        then:
        fake.body.toByteArray() == PAGE.getBytes(StandardCharsets.UTF_16)
    }

    void "the length held back is reported alike by every header accessor"() {
        given:
        def fake = new FakeResponse()
        // set before the filter wrapped the response
        fake.headers['Content-Length'] = ['5']
        List<String> checks = []

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            checks << describe(res)
            res.setContentLength(PAGE.length())
            checks << describe(res)
            res.setHeader('Content-Length', null)
            checks << describe(res)
            res.addHeader('Content-Length', String.valueOf(PAGE.length()))
            checks << describe(res)
            res.outputStream.write(PAGE.getBytes(StandardCharsets.US_ASCII))
        }

        then:
        checks == [
            '5|[5]|true|1',
            "${PAGE.length()}|[${PAGE.length()}]|true|1".toString(),
            'null|[]|false|0',
            "${PAGE.length()}|[${PAGE.length()}]|true|1".toString()
        ]
        new String(fake.body.toByteArray(), StandardCharsets.US_ASCII) == WITH_SCRIPT
        fake.headers['Content-Length'] == [String.valueOf(WITH_SCRIPT.length())]
    }

    void "a length set before the response was wrapped and removed by the application is not sent"() {
        given:
        def fake = new FakeResponse()
        fake.headers['Content-Length'] = ['5']

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            res.setHeader('Content-Length', null)
            res.outputStream.write(PAGE.getBytes(StandardCharsets.US_ASCII))
            // no longer a page the script goes into
            res.setStatus(404)
        }

        then:
        new String(fake.body.toByteArray(), StandardCharsets.US_ASCII) == PAGE
        !fake.headers.containsKey('Content-Length')
    }

    @Unroll
    void "a page of a response committed #description is sent as written, as long as the length sent"() {
        given: 'a response with a fixed length'
        def fake = new FakeResponse()
        fake.setType('text/html')
        fake.setLength(PAGE.length())
        byte[] page = PAGE.getBytes(StandardCharsets.US_ASCII)

        when:
        if (before) {
            fake.commit()
        }
        run(fake) { HttpServletResponse res ->
            res.outputStream.write(page, 0, 10)
            if (!before) {
                fake.commit()
            }
            res.outputStream.write(page, 10, page.length - 10)
        }

        then:
        new String(fake.body.toByteArray(), StandardCharsets.US_ASCII) == PAGE
        fake.headers['Content-Length'] == [String.valueOf(PAGE.length())]
        !fake.headers.containsKey('Cache-Control')

        where:
        description                    | before
        'before the filter wrapped it' | true
        'while the page is held back'  | false
    }

    void "a response the application does not flush is not committed by the filter"() {
        given:
        def fake = new FakeResponse()

        when:
        run(fake) { HttpServletResponse res ->
            PrintWriter writer = res.writer
            res.setContentType('application/json')
            writer.write('{}')
        }

        then:
        new String(fake.body.toByteArray(), StandardCharsets.UTF_8) == '{}'
        !fake.committed
        fake.flushes == 0
    }

    void "a write too large to hold back is sent after what was held, in order"() {
        given:
        def fake = new FakeResponse()
        byte[] prefix = '<html><body>'.getBytes(StandardCharsets.US_ASCII)
        byte[] large = new byte[LiveReloadScript.MAX_BUFFERED]
        Arrays.fill(large, (byte) 'a')

        when:
        run(fake) { HttpServletResponse res ->
            res.setContentType('text/html')
            ServletOutputStream out = res.outputStream
            out.write(prefix)
            out.write(large)
            out.write('</body></html>'.getBytes(StandardCharsets.US_ASCII))
        }

        then:
        byte[] body = fake.body.toByteArray()
        body.length == prefix.length + large.length + 14
        Arrays.equals(body, 0, prefix.length, prefix, 0, prefix.length)
        Arrays.equals(body, prefix.length, prefix.length + large.length, large, 0, large.length)
        new String(body, body.length - 14, 14, StandardCharsets.US_ASCII) == '</body></html>'
    }

    private void run(FakeResponse fake, Closure<?> servlet) {
        filter.doFilter(servletRequest('GET'), servletResponse(fake), { req, res -> servlet.call(res) } as FilterChain)
    }

    private static String describe(HttpServletResponse res) {
        int named = res.headerNames.count { String name -> name.equalsIgnoreCase('Content-Length') } as int
        "${res.getHeader('Content-Length')}|${res.getHeaders('Content-Length')}|${res.containsHeader('Content-Length')}|${named}"
    }

    private HttpServletRequest servletRequest(String method) {
        Map<String, Object> attributes = [:]
        Stub(HttpServletRequest) {
            getMethod() >> method
            getRequestURI() >> '/pages/page'
            getQueryString() >> 'id=7'
            getAttribute(_ as String) >> { String name -> attributes[name] }
            setAttribute(_ as String, _) >> { String name, Object value -> attributes[name] = value }
        }
    }

    private HttpServletResponse servletResponse(FakeResponse fake) {
        Stub(HttpServletResponse) {
            getOutputStream() >> fake.stream
            getWriter() >> { new PrintWriter(new OutputStreamWriter(fake.stream, fake.charset ?: 'ISO-8859-1')) }
            getStatus() >> { fake.status }
            setStatus(_ as Integer) >> { int status -> fake.status = status }
            getContentType() >> { fake.contentType() }
            setContentType(_) >> { String type -> fake.setType(type) }
            getCharacterEncoding() >> { fake.charset ?: 'ISO-8859-1' }
            setCharacterEncoding(_ as String) >> { String charset -> fake.charset = charset }
            setCharacterEncoding(_ as Charset) >> { Charset charset -> fake.charset = charset.name() }
            setContentLength(_ as Integer) >> { int length -> fake.setLength(length) }
            setContentLengthLong(_ as Long) >> { long length -> fake.setLength(length) }
            setHeader(_, _) >> { String name, String value ->
                if (value == null) {
                    fake.headers.remove(name)
                } else {
                    fake.headers[name] = [value]
                }
            }
            addHeader(_, _) >> { String name, String value -> fake.headers.computeIfAbsent(name) { [] } << value }
            getHeader(_) >> { String name -> fake.headers[name]?.get(0) }
            getHeaders(_) >> { String name -> fake.headers[name] ?: [] }
            getHeaderNames() >> { new ArrayList<>(fake.headers.keySet()) }
            containsHeader(_) >> { String name -> fake.headers.containsKey(name) }
            isCommitted() >> { fake.committed }
            getBufferSize() >> { fake.bufferSize }
            setBufferSize(_ as Integer) >> { int size ->
                if (fake.refuseResize || fake.committed || fake.body.size() > 0) {
                    throw new IllegalStateException("content written")
                }
                fake.bufferSize = size
            }
            flushBuffer() >> { fake.commit() }
            reset() >> {
                if (fake.committed) {
                    throw new IllegalStateException('committed')
                }
                fake.body.reset()
                fake.headers.clear()
                fake.status = 200
                fake.type = null
                fake.charset = null
            }
            resetBuffer() >> {
                if (fake.committed) {
                    throw new IllegalStateException('committed')
                }
                fake.body.reset()
            }
            sendError(*_) >> {
                fake.bodyAtRedirect = fake.body.toByteArray()
                fake.committed = true
            }
            sendRedirect(*_) >> { List<Object> args ->
                if (fake.committed) {
                    throw new IllegalStateException("committed")
                }
                fake.redirects << args
                fake.bodyAtRedirect = fake.body.toByteArray()
                fake.committed = true
            }
        }
    }

    /**
     * What reaches the container's response.
     */
    static class FakeResponse {
        final ByteArrayOutputStream body = new ByteArrayOutputStream()
        final Map<String, List<String>> headers = new TreeMap<>(String.CASE_INSENSITIVE_ORDER)
        final List<List<Object>> redirects = []
        byte[] bodyAtRedirect
        int status = 200
        String type
        String charset
        boolean committed
        int flushes
        // as a container does, what overflows the buffer is sent, with the status set then
        int bufferSize = Integer.MAX_VALUE
        boolean refuseResize
        Integer statusAtCommit
        final ServletOutputStream stream = new ServletOutputStream() {
            @Override
            boolean isReady() {
                true
            }

            @Override
            void setWriteListener(WriteListener writeListener) {
            }

            @Override
            void write(int b) {
                body.write(b)
                overflow()
            }

            @Override
            void write(byte[] b, int off, int len) {
                body.write(b, off, len)
                overflow()
            }

            @Override
            void flush() {
                commit()
            }
        }

        void commit() {
            if (!committed) {
                statusAtCommit = status
            }
            committed = true
            flushes++
        }

        void overflow() {
            // as a container that flushes its buffer once it is full
            if (!committed && body.size() >= bufferSize) {
                statusAtCommit = status
                committed = true
            }
        }

        void setLength(long length) {
            if (length < 0) {
                headers.remove('Content-Length')
            } else {
                headers['Content-Length'] = [String.valueOf(length)]
            }
        }

        void setType(String contentType) {
            if (contentType == null) {
                type = null
                return
            }
            int parameters = contentType.indexOf(';')
            type = (parameters < 0 ? contentType : contentType.substring(0, parameters)).trim()
            int charsetAt = contentType.toLowerCase(Locale.ROOT).indexOf('charset=')
            if (charsetAt >= 0) {
                charset = contentType.substring(charsetAt + 'charset='.length()).trim()
            }
        }

        String contentType() {
            type == null ? null : (charset != null ? "${type};charset=${charset}".toString() : type)
        }
    }
}
