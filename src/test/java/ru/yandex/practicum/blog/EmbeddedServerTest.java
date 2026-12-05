package ru.yandex.practicum.blog;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import ru.yandex.practicum.blog.controller.dto.ErrorResponse;
import org.springframework.test.context.ActiveProfiles;
import ru.yandex.practicum.blog.controller.dto.CreatePostRequest;
import ru.yandex.practicum.blog.controller.dto.PostResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.servlet.multipart.max-file-size=1KB",
        "spring.servlet.multipart.max-request-size=2KB"
})
@ActiveProfiles("test")
class EmbeddedServerTest {

    @Autowired
    private TestRestTemplate rest;

    @Test
    void rejectsMultipartWithoutBoundary() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        ResponseEntity<ErrorResponse> response = rest.exchange(
                "/api/posts/1/image", HttpMethod.PUT,
                new HttpEntity<>("invalid multipart body", headers), ErrorResponse.class);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(400, response.getBody().status());
        assertEquals("Invalid multipart request: check the boundary and file parts",
                response.getBody().message());
    }

    @Test
    void rejectsOversizedMultipartWithPayloadTooLarge() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("multipart/form-data; boundary=test-boundary"));
        String body = "--test-boundary\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"image.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n"
                + "a".repeat(4096) + "\r\n--test-boundary--\r\n";
        ResponseEntity<ErrorResponse> response = rest.exchange(
                "/api/posts/1/image", HttpMethod.PUT,
                new HttpEntity<>(body, headers), ErrorResponse.class);

        assertEquals(HttpStatus.PAYLOAD_TOO_LARGE, response.getStatusCode());
        assertNotNull(response.getBody());
        assertEquals(413, response.getBody().status());
    }

    @Test
    void servesPostThroughEmbeddedTomcat() {
        ResponseEntity<PostResponse> created = rest.postForEntity(
                "/api/posts",
                new CreatePostRequest("Проверка сервера", "Текст с кириллицей", List.of("java")),
                PostResponse.class
        );
        assertEquals(HttpStatus.CREATED, created.getStatusCode());
        PostResponse post = created.getBody();
        assertNotNull(post);
        assertNotNull(post.id());
        String path = "/api/posts/" + post.id();

        try {
            ResponseEntity<PostResponse> byGet = rest.getForEntity(path, PostResponse.class);
            ResponseEntity<PostResponse> byPost = rest.postForEntity(path, null, PostResponse.class);
            assertEquals(HttpStatus.OK, byGet.getStatusCode());
            assertEquals(HttpStatus.OK, byPost.getStatusCode());
            assertEquals(post, byGet.getBody());
            assertEquals(post, byPost.getBody());
        } finally {
            rest.delete(path);
        }
    }
}
