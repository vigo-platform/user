package ir.vigoapp.user.api.plan;

import ir.vigoapp.user.api.ApiException;
import ir.vigoapp.user.service.plan.SubscriptionProgramUploadService.StagedFile;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.tomcat.util.http.fileupload.MultipartStream;
import org.apache.tomcat.util.http.fileupload.impl.FileUploadIOException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.servlet.autoconfigure.MultipartProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.web.multipart.support.StandardServletMultipartResolver;
import org.springframework.web.servlet.DispatcherServlet;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.nio.file.StandardOpenOption.DELETE_ON_CLOSE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

final class ProgramUploadMultipart {
    private static final long FILE_LIMIT = 20L * 1024 * 1024;
    private static final long REQUEST_LIMIT = 21L * 1024 * 1024;
    private static final long STAGING_TIMEOUT = Duration.ofSeconds(15).toNanos();
    private static final String BOUNDARY = "[0-9A-Za-z'()+_.,/:=?-]{1,70}";
    private static final Pattern CONTENT_TYPE = Pattern.compile(
            "multipart/form-data[ \\t]*;[ \\t]*boundary[ \\t]*=[ \\t]*(?:\"(" + BOUNDARY + ")\"|(" + BOUNDARY + "))[ \\t]*",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern DISPOSITION_PARAMETER = Pattern.compile(
            "[ \\t]*;[ \\t]*(name|filename)[ \\t]*=[ \\t]*(\"(?:[^\"\\\\\\p{Cntrl}]|\\\\[\"\\\\])*\"|[^\\s;\"\\\\]+)",
            Pattern.CASE_INSENSITIVE);

    private ProgramUploadMultipart() { }

    static StagedFile stage(HttpServletRequest request, Path stagingDirectory) throws IOException {
        byte[] boundary = readBoundaryHeader(request);
        if (request.getContentLengthLong() > REQUEST_LIMIT) throw tooLarge();

        var body = new BoundedBody(request.getInputStream());
        var buffered = new BufferedInputStream(body);
        byte[] opening = ("--" + new String(boundary, US_ASCII) + "\r\n").getBytes(US_ASCII);
        buffered.mark(opening.length);
        if (!Arrays.equals(buffered.readNBytes(opening.length), opening)) throw invalidMultipart();
        buffered.reset();

        var multipart = new MultipartStream(buffered, boundary, null);
        multipart.setPartHeaderSizeMax(1024);
        multipart.setHeaderEncoding(UTF_8.name());
        try {
            if (!multipart.skipPreamble()) throw invalidMultipart();
            var headers = readFileHeaders(multipart.readHeaders());
            return stageFile(multipart, body, headers, stagingDirectory);
        } catch (MultipartStream.MalformedStreamException | FileUploadIOException e) {
            throw invalidMultipart();
        }
    }

    private static byte[] readBoundaryHeader(HttpServletRequest request) {
        var values = Collections.list(request.getHeaders("Content-Type"));
        if (values.size() > 1) throw invalidMultipart();
        String header = request.getContentType();
        if (header == null || !header.split(";", 2)[0].strip().equalsIgnoreCase("multipart/form-data")) {
            throw new ApiException(415, "UNSUPPORTED_MEDIA_TYPE", "Expected multipart/form-data",
                    "درخواست باید از نوع multipart/form-data باشد");
        }
        var matcher = CONTENT_TYPE.matcher(header.strip());
        if (!matcher.matches()) throw invalidMultipart();
        return (matcher.group(1) == null ? matcher.group(2) : matcher.group(1)).getBytes(US_ASCII);
    }

    private static FileHeaders readFileHeaders(String raw) {
        var headers = new HashMap<String, String>();
        for (String line : raw.split("\r\n")) {
            int separator = line.indexOf(':');
            if (separator < 1) throw invalidMultipart();
            String name = line.substring(0, separator).toLowerCase(Locale.ROOT);
            if (!("content-disposition".equals(name) || "content-type".equals(name))
                    || headers.putIfAbsent(name, line.substring(separator + 1).strip()) != null) {
                throw invalidMultipart();
            }
        }
        String disposition = headers.get("content-disposition");
        if (disposition == null || !disposition.regionMatches(true, 0, "form-data", 0, 9)) {
            throw invalidMultipart();
        }
        var parameters = new HashSet<String>();
        var matcher = DISPOSITION_PARAMETER.matcher(disposition);
        int position = 9;
        while (matcher.find(position)) {
            if (matcher.start() != position
                    || !parameters.add(matcher.group(1).toLowerCase(Locale.ROOT))) {
                throw invalidMultipart();
            }
            position = matcher.end();
        }
        if (!disposition.substring(position).isBlank() || parameters.size() != 2) throw invalidMultipart();

        try {
            var part = ContentDisposition.parse(disposition);
            if (!"file".equals(part.getName()) || part.getFilename() == null) throw invalidMultipart();
            if (part.getFilename().isBlank()) throw emptyFile();
            String type = headers.getOrDefault("content-type", MediaType.APPLICATION_OCTET_STREAM_VALUE);
            if ("multipart".equalsIgnoreCase(MediaType.parseMediaType(type).getType())) throw invalidMultipart();
            return new FileHeaders(part.getFilename(), type);
        } catch (IllegalArgumentException e) {
            throw invalidMultipart();
        }
    }

    private static StagedFile stageFile(MultipartStream multipart, BoundedBody body, FileHeaders headers, Path directory)
            throws IOException {
        MessageDigest digest = sha256();
        Path temp = Files.createTempFile(directory, "vigo-program-", ".part");
        FileChannel channel;
        try {
            channel = FileChannel.open(temp, READ, WRITE, DELETE_ON_CLOSE);
        } catch (IOException e) {
            Files.deleteIfExists(temp);
            throw e;
        }
        boolean staged = false;
        try {
            var output = Channels.newOutputStream(channel);
            var part = multipart.newInputStream();
            long size = 0;
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = part.read(buffer)) != -1) {
                size += count;
                if (size > FILE_LIMIT) throw tooLarge();
                digest.update(buffer, 0, count);
                output.write(buffer, 0, count);
            }
            if (multipart.readBoundary()) throw invalidMultipart();
            int trailer = nextByte(multipart, body);
            if (trailer != -1 && (trailer != '\r' || nextByte(multipart, body) != '\n' || nextByte(multipart, body) != -1)) {
                throw invalidMultipart();
            }
            if (size == 0) throw emptyFile();
            channel.position(0);
            staged = true;
            return new StagedFile(headers.filename(), headers.contentType(), size, HexFormat.of().formatHex(digest.digest()),
                    Channels.newInputStream(channel));
        } finally {
            if (!staged) channel.close();
        }
    }

    private static int nextByte(MultipartStream multipart, BoundedBody body) throws IOException {
        try {
            return Byte.toUnsignedInt(multipart.readByte());
        } catch (IOException e) {
            if (body.eof) return -1;
            throw e;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static ApiException invalidMultipart() {
        return new ApiException(400, "INVALID_MULTIPART", "Expected exactly one multipart file field named file",
                "درخواست باید دارای یک فایل برنامه باشد");
    }

    private static ApiException emptyFile() {
        return new ApiException(400, "INVALID_PROGRAM_FILE", "A non-empty program file is required",
                "فایل برنامه نباید خالی باشد");
    }

    private static ApiException tooLarge() {
        return new ApiException(413, "PROGRAM_FILE_TOO_LARGE", "Program file or multipart body exceeds the size limit",
                "حجم فایل برنامه بیش از حد مجاز است");
    }

    private record FileHeaders(String filename, String contentType) { }

    private static final class BoundedBody extends FilterInputStream {
        private final long started = System.nanoTime();
        private long size;
        private boolean eof;

        private BoundedBody(InputStream input) {
            super(input);
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            checkDeadline();
            int count = in.read(bytes, offset, length);
            checkDeadline();
            eof = count < 0;
            if (count > 0 && (size += count) > REQUEST_LIMIT) throw tooLarge();
            return count;
        }

        private void checkDeadline() {
            // Ingress must also enforce an absolute body deadline to interrupt stalled socket reads.
            if (System.nanoTime() - started >= STAGING_TIMEOUT) {
                throw new ApiException(408, "PROGRAM_UPLOAD_BODY_TIMEOUT", "Program upload body timed out",
                        "زمان دریافت فایل برنامه به پایان رسید");
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "app.subscription-program-upload.enabled", havingValue = "true")
    static class ResolverConfiguration {
        @Bean(name = DispatcherServlet.MULTIPART_RESOLVER_BEAN_NAME)
        @ConditionalOnProperty(name = "spring.servlet.multipart.enabled", havingValue = "true", matchIfMissing = true)
        StandardServletMultipartResolver multipartResolver(MultipartProperties properties) {
            var upload = PathPatternRequestMatcher.withDefaults().matcher(
                    HttpMethod.POST, SubscriptionProgramUploadController.PATH);
            var shared = PathPatternRequestMatcher.withDefaults().matcher(
                    HttpMethod.POST, SubscriptionProgramUploadController.SHARED_PATH);
            var resolver = new StandardServletMultipartResolver() {
                @Override
                public boolean isMultipart(HttpServletRequest request) {
                    return super.isMultipart(request) && !upload.matches(request) && !shared.matches(request);
                }
            };
            resolver.setResolveLazily(properties.isResolveLazily());
            resolver.setStrictServletCompliance(properties.isStrictServletCompliance());
            return resolver;
        }
    }
}
