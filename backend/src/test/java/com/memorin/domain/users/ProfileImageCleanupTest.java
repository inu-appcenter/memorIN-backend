package com.memorin.domain.users;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.JsonNode;
import com.memorin.domain.users.dto.UpdateMyProfileRequest;
import com.memorin.domain.users.entity.User;
import com.memorin.domain.users.service.UserService;
import com.memorin.global.media.exception.UploadReservationInvalidException;
import com.memorin.global.media.service.MediaUploadCommitService;
import com.memorin.support.PostgresTestSupport;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

/**
 * #313: 프로필 이미지를 바꾸거나 지우면 이전 오브젝트의 키가 삭제 대기열에 남아야 한다.
 * 남지 않으면 버킷에 있는 파일을 가리키는 기록이 사라져 정리 배치가 회수할 수 없다.
 */
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ProfileImageCleanupTest extends PostgresTestSupport {

    @MockitoBean
    private MediaUploadCommitService mediaUploadCommitService;

    @Autowired
    private UserService userService;

    @Autowired
    private TransactionTemplate tx;

    @PersistenceContext
    private EntityManager em;

    private UUID seedUser(String profileImageKey) {
        return tx.execute(status -> {
            String tag = "p" + UUID.randomUUID().toString().substring(0, 8);
            User user = new User(tag + "@memorin.test", "hash", tag, tag, null);
            user.updateProfile(null, false, null, false, profileImageKey, true);
            em.persist(user);
            return user.getId();
        });
    }

    private static String key(String name) {
        return "uploads/" + name + "-" + UUID.randomUUID() + ".png";
    }

    private static UpdateMyProfileRequest changeImage(String key) {
        JsonNode node = key == null ? JsonNodeFactory.instance.nullNode() : JsonNodeFactory.instance.textNode(key);
        return new UpdateMyProfileRequest(null, node, null);
    }

    private String currentKey(UUID userId) {
        return tx.execute(status -> em.find(User.class, userId).getProfileImageKey());
    }

    private long queued(String fileKey) {
        return tx.execute(status -> em.createQuery(
                "SELECT COUNT(q) FROM MediaDeletionQueue q WHERE q.fileKey = :k", Long.class)
            .setParameter("k", fileKey).getSingleResult());
    }

    @Test
    void 이미지를_교체하면_이전_키만_대기열에_남는다() {
        String oldKey = key("old");
        String newKey = key("new");
        UUID userId = seedUser(oldKey);

        userService.updateMyProfile(userId, changeImage(newKey));

        assertThat(currentKey(userId)).isEqualTo(newKey);
        assertThat(queued(oldKey)).isEqualTo(1);
        assertThat(queued(newKey)).isZero();
    }

    @Test
    void 이미지를_지우면_이전_키가_대기열에_남는다() {
        String oldKey = key("old");
        UUID userId = seedUser(oldKey);

        userService.updateMyProfile(userId, changeImage(null));

        assertThat(currentKey(userId)).isNull();
        assertThat(queued(oldKey)).isEqualTo(1);
    }

    @Test
    void 이미지를_건드리지_않은_수정은_대기열에_넣지_않는다() {
        String oldKey = key("old");
        UUID userId = seedUser(oldKey);

        userService.updateMyProfile(userId,
            new UpdateMyProfileRequest(JsonNodeFactory.instance.textNode("새 이름"), null, null));

        assertThat(currentKey(userId)).isEqualTo(oldKey);
        assertThat(queued(oldKey)).isZero();
    }

    @Test
    void 새_이미지_확정에_실패하면_이전_이미지를_그대로_둔다() {
        String oldKey = key("old");
        String badKey = key("bad");
        UUID userId = seedUser(oldKey);
        given(mediaUploadCommitService.commitUpload(eq(userId), eq(badKey)))
            .willThrow(new UploadReservationInvalidException(badKey));

        assertThatThrownBy(() -> userService.updateMyProfile(userId, changeImage(badKey)))
            .isInstanceOf(UploadReservationInvalidException.class);

        assertThat(currentKey(userId)).isEqualTo(oldKey);
        assertThat(queued(oldKey)).isZero();
    }

    // 두 요청이 같은 이전 키를 읽으면, 나중 요청이 덮어쓴 앞 요청의 이미지는 어디에도 기록되지 않는다.
    @Test
    void 동시에_교체해도_밀려난_이미지를_모두_대기열에_남긴다() throws Exception {
        String oldKey = key("old");
        String first = key("a");
        String second = key("b");
        UUID userId = seedUser(oldKey);

        // 둘 다 사용자를 읽은 뒤에 진행시킨다. 행 잠금이 있으면 한쪽만 들어오므로 짧게 기다리고 넘어간다.
        CountDownLatch bothInside = new CountDownLatch(2);
        given(mediaUploadCommitService.commitUpload(eq(userId), any())).willAnswer(invocation -> {
            bothInside.countDown();
            bothInside.await(2, TimeUnit.SECONDS);
            return 1000L;
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<?>> results = List.of(
                pool.submit(() -> userService.updateMyProfile(userId, changeImage(first))),
                pool.submit(() -> userService.updateMyProfile(userId, changeImage(second))));
            for (Future<?> result : results) result.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        String winner = currentKey(userId);
        String loser = winner.equals(first) ? second : first;
        assertThat(queued(oldKey)).isEqualTo(1);
        assertThat(queued(loser)).isEqualTo(1);
        assertThat(queued(winner)).isZero();
    }
}
