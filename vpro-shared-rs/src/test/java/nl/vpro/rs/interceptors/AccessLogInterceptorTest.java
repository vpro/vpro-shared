package nl.vpro.rs.interceptors;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;

import jakarta.ws.rs.container.ContainerRequestContext;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AccessLogInterceptorTest {

    private static final String BODY = "<program />";

    @TempDir
    Path filesPath;

    @ParameterizedTest
    @ValueSource(strings = {
        "application/xml",
        "application/json",
        "application/xml;charset=UTF-8",
        "application/json; charset=utf-8",
        "application/xml ; charset=UTF-8"
    })
    void logsBody(String contentType) throws IOException {
        ContainerRequestContext context = post(contentType);

        interceptor().filter(context);

        ArgumentCaptor<InputStream> stream = ArgumentCaptor.forClass(InputStream.class);
        verify(context).setEntityStream(stream.capture());
        try (InputStream in = stream.getValue()) {
            assertThat(in.readAllBytes()).asString(UTF_8).isEqualTo(BODY);
        }
        try (var files = Files.list(filesPath)) {
            assertThat(files).singleElement().satisfies(f -> assertThat(f).hasContent(BODY));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/xml-dtd", "application/octet-stream", "video/mp4"})
    void ignoresOtherContentTypes(String contentType) throws IOException {
        ContainerRequestContext context = post(contentType);

        interceptor().filter(context);

        verify(context, never()).setEntityStream(any());
        assertThat(filesPath).isEmptyDirectory();
    }

    private AccessLogInterceptor interceptor() throws IOException {
        AccessLogInterceptor interceptor = new AccessLogInterceptor();
        interceptor.setEnabled(true);
        interceptor.setFilesPath(filesPath.toString());
        return interceptor;
    }

    private static ContainerRequestContext post(String contentType) {
        ContainerRequestContext context = mock(ContainerRequestContext.class);
        when(context.getMethod()).thenReturn("POST");
        when(context.getHeaderString("content-type")).thenReturn(contentType);
        when(context.getEntityStream()).thenReturn(new ByteArrayInputStream(BODY.getBytes(UTF_8)));
        return context;
    }
}
