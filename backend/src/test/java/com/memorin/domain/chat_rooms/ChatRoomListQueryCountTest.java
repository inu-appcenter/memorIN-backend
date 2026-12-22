package com.memorin.domain.chat_rooms;

import com.memorin.domain.chat_room_members.entity.ChatRoomMembers;
import com.memorin.domain.chat_rooms.dto.response.ChatRoomSummaryResponse;
import com.memorin.domain.chat_rooms.entity.ChatRooms;
import com.memorin.domain.chat_rooms.service.ChatRoomService;
import com.memorin.domain.messages.entity.Messages;
import com.memorin.domain.users.entity.User;
import com.memorin.support.PostgresTestSupport;
import com.memorin.support.QueryCountInspector;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

// 내 채팅방 목록 조회가 방 개수에 비례해 SQL을 늘리지 않는지(N+1 없음) 실측한다.
//
// listMyRooms는 멤버 행을 가져온 뒤 m.getRoom()으로 방 이름·타입을 읽는다. room이 LAZY라
// fetch 전략이 빠지면 방 1개당 SELECT가 1번씩 더 나간다. 채팅 첫 화면이라 방이 20개면
// 쿼리도 21개가 되고 그대로 체감된다(docs/sprint4-code-review.md §11-3).
//
// 측정 방식과 주의사항은 FollowListQueryCountTest와 같다 —
// 데이터를 심는 트랜잭션과 측정 트랜잭션을 분리해야 1차 캐시가 조회를 가로채지 않는다.
@SpringBootTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
class ChatRoomListQueryCountTest extends PostgresTestSupport {

    @DynamicPropertySource
    static void registerQueryCounter(DynamicPropertyRegistry registry) {
        QueryCountInspector.register(registry);
    }

    @Autowired
    private ChatRoomService chatRoomService;

    @Autowired
    private TransactionTemplate tx;

    @PersistenceContext
    private EntityManager em;

    private UUID seedRooms(String tag, int roomCount) {
        UUID[] ownerId = new UUID[1];
        UUID[] senderId = new UUID[1];
        List<UUID> roomIds = new ArrayList<>();

        tx.execute(status -> {
            User owner = new User(tag + "@memorin.test", "hash", tag, tag, null);
            User sender = new User(tag + "-sender@memorin.test", "hash", tag + "-sender", tag + "-sender", null);
            em.persist(owner);
            em.persist(sender);
            for (int i = 0; i < roomCount; i++) {
                ChatRooms room = ChatRooms.createGroup("%s-room-%d".formatted(tag, i));
                em.persist(room);
                em.persist(ChatRoomMembers.ofOwner(room, owner));
                roomIds.add(room.getId());
            }
            em.flush();
            ownerId[0] = owner.getId();
            senderId[0] = sender.getId();
            return null;
        });

        // 멤버 생성(joined_at)과 메시지 발송(sent_at)을 반드시 별도 트랜잭션으로 분리한다.
        // Postgres now()/CURRENT_TIMESTAMP는 트랜잭션 시작 시각을 반환하므로 같은 트랜잭션
        // 안에서 둘 다 찍으면 완전히 같은 값이 되어, 아래 unread 집계 쿼리의
        //   m.sent_at > GREATEST(crm.last_read_at, crm.joined_at)
        // 조건이 항상 거짓이 된다 — 실제로 unreadCount가 1이어야 할 상황에서 0이 나온 원인.
        tx.execute(status -> {
            User sender = em.getReference(User.class, senderId[0]);
            for (UUID roomId : roomIds) {
                ChatRooms room = em.getReference(ChatRooms.class, roomId);
                em.persist(Messages.createText(room, sender, "{\"type\":\"TEXT\",\"text\":\"hi\"}"));
            }
            return null;
        });

        return ownerId[0];
    }

    private long countQueriesForRooms(UUID userId, int expected) {
        QueryCountInspector.reset();

        List<ChatRoomSummaryResponse> rooms = chatRoomService.listMyRooms(userId);

        // 방 이름까지 실제로 읽혔는지 확인한다. 이름을 안 읽으면 LAZY 프록시가 초기화되지
        // 않아 N+1이 있어도 이 테스트가 통과해 버린다.
        assertThat(rooms).hasSize(expected);
        assertThat(rooms).allSatisfy(r -> assertThat(r.name()).isNotBlank());
        // unreadCount·lastMessage도 실제로 채워졌는지 확인한다 — activity 조회를 안 태우면
        // 이 값들이 비어 있어도(0·null) 쿼리 수 비교만으로는 드러나지 않는다.
        assertThat(rooms).allSatisfy(r -> {
            assertThat(r.unreadCount()).isEqualTo(1);
            assertThat(r.lastMessage()).isNotNull();
        });

        return QueryCountInspector.count();
    }

    @Test
    void 채팅방_개수를_늘려도_쿼리는_늘지_않는다() {
        // given — 방 개수만 3배 차이
        String few = "few" + UUID.randomUUID().toString().substring(0, 6);
        String many = "many" + UUID.randomUUID().toString().substring(0, 6);
        UUID fewUser = seedRooms(few, 3);
        UUID manyUser = seedRooms(many, 9);

        // when
        long fewQueries = countQueriesForRooms(fewUser, 3);
        long manyQueries = countQueriesForRooms(manyUser, 9);

        System.out.printf("%n>>> 채팅방 3개 → SQL %d개%n", fewQueries);
        System.out.printf(">>> 채팅방 9개 → SQL %d개%n%n", manyQueries);

        // 방이 3배 늘었는데 쿼리도 따라 늘면 N+1이다.
        assertThat(manyQueries)
            .as("방 개수에 비례해 쿼리가 늘어나면 N+1")
            .isEqualTo(fewQueries);
    }
}
