package ru.yandex.practicum.blog.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;
import ru.yandex.practicum.blog.exception.BadRequestException;
import ru.yandex.practicum.blog.exception.NotFoundException;
import ru.yandex.practicum.blog.model.PageResult;
import ru.yandex.practicum.blog.model.PostData;
import ru.yandex.practicum.blog.model.PostDetails;
import ru.yandex.practicum.blog.model.PostSummary;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import ru.yandex.practicum.blog.dao.PostRepository;
import ru.yandex.practicum.blog.dao.CommentRepository;
import ru.yandex.practicum.blog.dao.PostQueryDao;
import ru.yandex.practicum.blog.dao.PostTagDao;
import ru.yandex.practicum.blog.service.impl.PostServiceImpl;

import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Sql(scripts = "/clean.sql", executionPhase = Sql.ExecutionPhase.BEFORE_TEST_METHOD)
class PostServiceIntegrationTest {

    @Autowired
    private PostService postService;

    @Autowired
    private CommentService commentService;

    @Autowired
    private PostImageService postImageService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private PostRepository postRepository;

    @Autowired
    private CommentRepository commentRepository;

    @Autowired
    private PostQueryDao postQueryDao;

    @Autowired
    private PostTagDao postTagDao;

    @Test
    void keepsConcurrentLikeWhenUpdatingPost() throws Exception {
        PostDetails created = createPost("Original", List.of("old"));
        CountDownLatch postRead = new CountDownLatch(1);
        CountDownLatch likeCommitted = new CountDownLatch(1);
        PostRepository delayedRepository = mock(PostRepository.class, delegatesTo(postRepository));
        doAnswer(invocation -> {
            var result = postRepository.findById(created.id());
            postRead.countDown();
            assertTrue(likeCommitted.await(10, TimeUnit.SECONDS));
            return result;
        }).when(delayedRepository).findById(created.id());
        PostServiceImpl service = new PostServiceImpl(
                delayedRepository, commentRepository, postQueryDao, postTagDao);
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);

        try (var executor = Executors.newFixedThreadPool(2)) {
            var update = executor.submit(() -> transaction.execute(status -> service.updatePost(
                    created.id(), new PostData("Updated", "New text", List.of("new")))));
            try {
                assertTrue(postRead.await(10, TimeUnit.SECONDS));
                var like = executor.submit(() -> postService.addLike(created.id()));
                assertEquals(1L, like.get(10, TimeUnit.SECONDS));
            } finally {
                likeCommitted.countDown();
            }
            assertEquals(1L, update.get(10, TimeUnit.SECONDS).likesCount());
        }
        PostDetails loaded = postService.getPost(created.id());
        assertEquals("Updated", loaded.title());
        assertEquals("New text", loaded.text());
        assertEquals(List.of("new"), loaded.tags());
        assertEquals(1L, loaded.likesCount());
    }

    @Test
    void rollsBackContentAndTagsWhenTagReplacementFails() {
        PostDetails created = createPost("Original", List.of("first", "second"));
        jdbcTemplate.execute("ALTER TABLE post_tags ADD CONSTRAINT test_reject_tag"
                + " CHECK (tag <> 'rejected')");
        try {
            assertThrows(DataIntegrityViolationException.class, () -> postService.updatePost(
                    created.id(), new PostData("Updated", "New text", List.of("new", "rejected"))));

            PostDetails loaded = postService.getPost(created.id());
            assertEquals(created.id(), loaded.id());
            assertEquals(created.title(), loaded.title());
            assertEquals(created.text(), loaded.text());
            assertEquals(Set.copyOf(created.tags()), Set.copyOf(loaded.tags()));
            assertEquals(created.tags().size(), loaded.tags().size());
            assertEquals(created.likesCount(), loaded.likesCount());
            assertEquals(created.commentsCount(), loaded.commentsCount());
        } finally {
            jdbcTemplate.execute("ALTER TABLE post_tags DROP CONSTRAINT test_reject_tag");
        }
    }

    @Test
    void createsPostWithNormalizedTagsAndLoadsItBack() {
        PostDetails created = postService.createPost(new PostData(
                "  My post  ",
                "Hello **world**",
                List.of("java", "#spring", "java")
        ));

        assertNotNull(created.id());
        assertEquals("My post", created.title());
        assertEquals("Hello **world**", created.text());
        assertEquals(Set.of("java", "spring"), Set.copyOf(created.tags()));
        assertEquals(0, created.likesCount());
        assertEquals(0, created.commentsCount());

        PostDetails loaded = postService.getPost(created.id());
        assertEquals(created.id(), loaded.id());
        assertEquals("My post", loaded.title());
        assertEquals("Hello **world**", loaded.text());
        assertEquals(Set.of("java", "spring"), Set.copyOf(loaded.tags()));
    }

    @Test
    void updatesPostAndReplacesTagsKeepingLikes() {
        PostDetails created = postService.createPost(new PostData(
                "Original",
                "Original text",
                List.of("java", "backend")
        ));
        postService.addLike(created.id());

        PostDetails updated = postService.updatePost(created.id(), new PostData(
                "Updated",
                "Updated text",
                List.of("kotlin", "backend")
        ));

        assertEquals("Updated", updated.title());
        assertEquals("Updated text", updated.text());
        assertEquals(1, updated.likesCount());
        assertEquals(Set.of("kotlin", "backend"), Set.copyOf(updated.tags()));

        PostDetails loaded = postService.getPost(created.id());
        assertEquals("Updated", loaded.title());
        assertEquals(1, loaded.likesCount());
        assertEquals(Set.of("kotlin", "backend"), Set.copyOf(loaded.tags()));
        assertEquals(2L, countRows("post_tags", created.id()));
    }

    @Test
    void deletesPostTogetherWithCommentsTagsAndImage() {
        PostDetails created = postService.createPost(new PostData(
                "To delete",
                "Text",
                List.of("java")
        ));
        commentService.createComment(created.id(), "First comment");
        postImageService.saveImage(created.id(), "picture.png", "image/png", new byte[]{1, 2, 3});

        postService.deletePost(created.id());

        assertThrows(NotFoundException.class, () -> postService.getPost(created.id()));
        assertEquals(0L, countRows("comments", created.id()));
        assertEquals(0L, countRows("post_tags", created.id()));
        assertEquals(0L, countRows("post_images", created.id()));
    }

    @Test
    void truncatesTextOnlyInTheFeed() {
        String longText = "a".repeat(200);
        PostDetails created = postService.createPost(new PostData(
                "Long post",
                longText,
                List.of()
        ));

        PageResult<PostSummary> page = postService.getPosts("", 1, 10);
        PostSummary summary = page.items().get(0);

        assertEquals(129, summary.text().codePointCount(0, summary.text().length()));
        assertTrue(summary.text().endsWith("…"));
        assertEquals(128, summary.text().substring(0, summary.text().length() - 1)
                .codePointCount(0, 128));

        assertEquals(longText, postService.getPost(created.id()).text());
    }

    @Test
    void searchesByTitleSubstringAndTagsWithAndLogic() {
        createPost("Spring Boot and Java", List.of("java", "spring"));
        createPost("Spring Framework", List.of("java"));
        createPost("Cooking", List.of("food"));
        createPost("Java Performance", List.of("java", "performance"));

        assertTitles("spring #java", "Spring Boot and Java", "Spring Framework");
        assertTitles("#java #spring", "Spring Boot and Java");
        assertTitles("boot #java", "Spring Boot and Java");
        assertTitles("BOOT #JAVA", "Spring Boot and Java");
        assertTitles("boot #food");
        assertTitles("#java", "Spring Boot and Java", "Spring Framework", "Java Performance");
        assertEquals(4, postService.getPosts("", 1, 10).items().size());
    }

    @Test
    void paginatesPostsFromNewestToOldest() {
        for (int i = 1; i <= 5; i++) {
            createPost("Post " + i, List.of());
        }

        PageResult<PostSummary> firstPage = postService.getPosts("", 1, 2);
        assertEquals(List.of("Post 5", "Post 4"),
                firstPage.items().stream().map(PostSummary::title).toList());
        assertFalse(firstPage.hasPrev());
        assertTrue(firstPage.hasNext());
        assertEquals(3, firstPage.lastPage());

        PageResult<PostSummary> lastPage = postService.getPosts("", 3, 2);
        assertEquals(List.of("Post 1"),
                lastPage.items().stream().map(PostSummary::title).toList());
        assertTrue(lastPage.hasPrev());
        assertFalse(lastPage.hasNext());
        assertEquals(3, lastPage.lastPage());
    }

    @Test
    void returnsEmptyPageWhenPageNumberIsOutOfRange() {
        createPost("Only post", List.of());

        PageResult<PostSummary> page = postService.getPosts("", 10, 5);

        assertTrue(page.items().isEmpty());
        assertTrue(page.hasPrev());
        assertFalse(page.hasNext());
        assertEquals(1, page.lastPage());
    }

    @Test
    void incrementsLikesAndReturnsTheNewValue() {
        PostDetails created = postService.createPost(new PostData("Likes", "Text", List.of()));

        assertEquals(1, postService.addLike(created.id()));
        assertEquals(2, postService.addLike(created.id()));
        assertEquals(2, postService.getPost(created.id()).likesCount());

        assertThrows(NotFoundException.class, () -> postService.addLike(999_999));
    }

    @Test
    void countsCommentsInPostResponses() {
        PostDetails created = postService.createPost(new PostData("Comments", "Text", List.of()));
        commentService.createComment(created.id(), "First");
        commentService.createComment(created.id(), "Second");

        assertEquals(2, postService.getPost(created.id()).commentsCount());
        assertEquals(2, postService.getPosts("", 1, 10).items().get(0).commentsCount());

        commentService.deleteComment(created.id(), commentService.getComments(created.id()).get(0).getId());
        assertEquals(1, postService.getPost(created.id()).commentsCount());
    }

    @Test
    void rejectsInvalidPostDataAndPagination() {
        assertThrows(BadRequestException.class,
                () -> postService.createPost(new PostData(" ", "Text", List.of())));
        assertThrows(BadRequestException.class,
                () -> postService.createPost(new PostData("Title", null, List.of())));
        assertThrows(BadRequestException.class,
                () -> postService.createPost(new PostData("Title", "Text", null)));
        assertThrows(BadRequestException.class,
                () -> postService.getPosts("", 0, 5));
        assertThrows(BadRequestException.class,
                () -> postService.getPosts("", 1, 0));
        assertThrows(NotFoundException.class,
                () -> postService.getPost(999_999));
    }

    private PostDetails createPost(String title, List<String> tags) {
        return postService.createPost(new PostData(title, "Text of " + title, tags));
    }

    private void assertTitles(String search, String... expectedTitles) {
        List<String> actual = postService.getPosts(search, 1, 10).items().stream()
                .map(PostSummary::title)
                .toList();
        assertEquals(Set.of(expectedTitles), Set.copyOf(actual),
                "Unexpected posts for search: " + search);
    }

    private long countRows(String table, long postId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM " + table + " WHERE post_id = ?",
                Long.class,
                postId
        );
        return count == null ? 0L : count;
    }
}
