package com.memorin.domain.users.service;

import com.memorin.domain.users.dto.*;
import com.memorin.domain.follows.entity.Follow_state;
import com.memorin.domain.follows.entity.Follows;
import com.memorin.domain.follows.repository.FollowRepository;
import com.memorin.domain.media_deletion.entity.MediaDeletionQueue;
import com.memorin.domain.media_deletion.repository.MediaDeletionQueueRepository;
import com.memorin.domain.users.entity.User;
import com.memorin.domain.users.repository.UserRepository;
import com.memorin.domain.auth.repository.RefreshTokenRepository;
import com.memorin.domain.fcm_token.repository.FcmTokenRepository;
import com.memorin.domain.web_push.repository.WebPushSubscriptionRepository;
import com.memorin.domain.pending_upload.entity.PendingUpload;
import com.memorin.domain.pending_upload.repository.PendingUploadRepository;
import com.memorin.domain.auth.event.UserSessionsRevoked;
import com.memorin.domain.chat_rooms.service.ChatRoomService;
import com.memorin.global.common.ErrorCode;
import com.memorin.global.exception.BusinessException;
import com.memorin.global.media.service.PresignedDownloadService;
import com.memorin.global.media.service.UserMediaDeletionService;
import com.memorin.global.media.service.MediaUploadCommitService;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.data.domain.Pageable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
@Transactional
@RequiredArgsConstructor
public class UserService {

    private static final int DEFAULT_PAGE_SIZE = 20;
    private static final int MAX_PAGE_SIZE = 50;

    private final UserRepository userRepository;
    private final FollowRepository followRepository;
    private final PresignedDownloadService presignedDownloadService;
    private final RefreshTokenRepository refreshTokenRepository;
    private final FcmTokenRepository fcmTokenRepository;
    private final WebPushSubscriptionRepository webPushSubscriptionRepository;
    private final PendingUploadRepository pendingUploadRepository;
    private final ChatRoomService chatRoomService;
    private final ApplicationEventPublisher eventPublisher;
    private final UserMediaDeletionService userMediaDeletionService;
    private final MediaUploadCommitService mediaUploadCommitService;
    private final MediaDeletionQueueRepository mediaDeletionQueueRepository;

    // PostService.normalizeSize와 같은 규칙. 클라이언트가 size=100000을 보내면 그대로
    // PageRequest에 실려 100만 행을 로드하고, size=-1이면 PageRequest.of가 예외를 던져 500이 된다.
    private int normalizeSize(Integer size) {
        if (size == null) return DEFAULT_PAGE_SIZE;
        return Math.min(Math.max(size, 1), MAX_PAGE_SIZE);
    }

    // 검색어를 LIKE 패턴으로 바꾼다.
    // 사용자가 입력한 %, _ 는 LIKE의 와일드카드라 그대로 넘기면 검색어가 아니라 패턴이 된다.
    // (검색창에 "%" 한 글자만 쳐도 전체 유저가 나갔다.)
    // 백슬래시를 먼저 이스케이프해야 한다 — 나중에 하면 앞에서 붙인 이스케이프 문자까지 다시 escape된다.
    private String toLikePattern(String keyword) {
        String escaped = keyword
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_");

        return "%" + escaped + "%";
    }

    @Transactional(readOnly = true)
    public UserSearchPageResponse searchUsers(String keyword, UUID cursor, Integer size) {

        int limit = normalizeSize(size);
        Pageable pageable = PageRequest.of(0, limit + 1);

        String pattern = toLikePattern(keyword);

        List<User> users = cursor == null
            ? userRepository.searchUsersFirstPage(pattern, pageable)
            : userRepository.searchUsersAfterCursor(pattern, cursor, pageable);

        boolean hasNext = false;

        if (users.size() == limit + 1) {
            hasNext = true;
            users.remove(limit);
        }

        List<UserSearchResponse> items = new ArrayList<>();

        for (User user : users) {
            UserSearchResponse response = new UserSearchResponse(
                user.getId(),
                user.getUsername(),
                user.getDisplayName(),
                user.getBio()
            );

            items.add(response);
        }

        UUID nextCursor = null;

        if (hasNext && items.size() > 0) {
            nextCursor = items.get(items.size() - 1).id();
        }

        return new UserSearchPageResponse(items, nextCursor, hasNext);
    }

    public MyPageResponseDto getMyPage(UUID userId) {

        User user = userRepository.findByIdAndDeletedAtIsNull(userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.USER_001));

        return new MyPageResponseDto(
            user.getId(),
            user.getEmail(),
            user.getUsername(),
            user.getDisplayName(),
            user.getBio(),
            resolveProfileImageUrl(user.getProfileImageKey()),
            user.getCreatedAt()
        );
    }

    public MyPageResponseDto updateMyProfile(UUID userId, UpdateMyProfileRequest request) {
        request.validate();
        // 이미지를 바꿀 때는 행을 잠그고 이전 키를 읽는다. 잠그지 않으면 동시에 온 두 요청이 같은 이전 키를
        // 읽어, 먼저 저장된 이미지의 키가 대기열에 남지 않고 사라진다(#313).
        User user = (request.hasProfileImageKey()
                ? userRepository.findByIdForUpdate(userId).filter(found -> found.getDeletedAt() == null)
                : userRepository.findByIdAndDeletedAtIsNull(userId))
            .orElseThrow(() -> new BusinessException(ErrorCode.USER_001));
        String previousImageKey = user.getProfileImageKey();

        if (request.hasProfileImageKey() && !request.profileImageKey().isNull()) {
            mediaUploadCommitService.commitUpload(userId, request.profileImageKeyValue());
        }

        user.updateProfile(
            request.displayNameValue(), request.hasDisplayName(),
            request.bioValue(), request.hasBio(),
            request.profileImageKeyValue(), request.hasProfileImageKey()
        );

        if (request.hasProfileImageKey() && previousImageKey != null) {
            // 오브젝트는 정리 배치(DeletedMediaCleanupJob)가 유예 기간 후 지운다.
            mediaDeletionQueueRepository.save(MediaDeletionQueue.of(previousImageKey));
        }

        return new MyPageResponseDto(
            user.getId(), user.getEmail(), user.getUsername(), user.getDisplayName(), user.getBio(),
            resolveProfileImageUrl(user.getProfileImageKey()), user.getCreatedAt()
        );
    }

    public void withdraw(UUID userId) {
        User user = userRepository.findByIdAndDeletedAtIsNull(userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.USER_001));

        String profileImageKey = user.getProfileImageKey();
        List<PendingUpload> pendingUploads = pendingUploadRepository.findByUserId(userId);

        // Delete storage first so a failure cannot leave a deactivated account with retained
        // personal media. The transaction rolls back if an object cannot be removed.
        userMediaDeletionService.delete(profileImageKey);
        for (PendingUpload pendingUpload : pendingUploads) {
            userMediaDeletionService.delete(pendingUpload.getObjectKey());
        }

        refreshTokenRepository.deleteById(userId);
        fcmTokenRepository.deleteByUserId(userId);
        webPushSubscriptionRepository.deleteByUserId(userId);
        pendingUploadRepository.deleteAll(pendingUploads);
        followRepository.deleteByFollowerIdOrFollowingId(userId, userId);

        // The account can no longer authenticate, and leaving its rooms stops future delivery
        // attempts. Existing messages remain and identify only the anonymised user row.
        // 나가기와 같은 경로를 탄다: 그룹 방장이면 방장이 넘어가고 멤버십 캐시도 무효화된다(#347, #304).
        chatRoomService.leaveAllRooms(userId);

        user.withdraw();
        // 이미 열린 웹소켓 세션은 토큰과 무관하게 살아 있으므로 커밋 후 끊는다.
        eventPublisher.publishEvent(new UserSessionsRevoked(userId));
    }

    @Transactional(readOnly = true)
    public UserFollowPageResponse getFollowers(UUID userId, UUID cursor, int size) {

        int limit = normalizeSize(size);
        Pageable pageable = PageRequest.of(0, limit + 1);

        // 커서 유무로 쿼리를 갈라 쓴다. 이유는 FollowRepository 주석 참고
        // (하나로 합쳐 :cursor IS NULL OR ... 로 쓰면 커서가 Index Cond가 아니라 Filter로 밀린다).
        List<Follows> follows = cursor == null
            ? followRepository.findFollowersFirstPage(userId, Follow_state.ACCEPTED, pageable)
            : followRepository.findFollowersAfterCursor(userId, Follow_state.ACCEPTED, cursor, pageable);

        boolean hasNext = false;

        if (follows.size() == limit + 1) {
            hasNext = true;
            follows.remove(limit);
        }

        List<UserFollowResponse> items = new ArrayList<>();

        for (Follows follow : follows) {
            User user = follow.getFollower();
            UserFollowResponse response = UserFollowResponse.from(user, resolveProfileImageUrl(user.getProfileImageKey()));
            items.add(response);
        }

        UUID nextCursor = null;

        if (hasNext && items.size() > 0) {
            nextCursor = follows.get(follows.size() - 1).getId();
        }

        return new UserFollowPageResponse(
            items,
            nextCursor,
            hasNext
        );
    }

    @Transactional(readOnly = true)
    public UserFollowPageResponse getFollowings(UUID userId, UUID cursor, int size) {

        int limit = normalizeSize(size);
        Pageable pageable = PageRequest.of(0, limit + 1);

        List<Follows> follows = cursor == null
            ? followRepository.findFollowingsFirstPage(userId, Follow_state.ACCEPTED, pageable)
            : followRepository.findFollowingsAfterCursor(userId, Follow_state.ACCEPTED, cursor, pageable);

        boolean hasNext = false;

        if (follows.size() == limit + 1) {
            hasNext = true;
            follows.remove(limit);
        }

        List<UserFollowResponse> items = new ArrayList<>();

        for (Follows follow : follows) {
            User user = follow.getFollowing();
            UserFollowResponse response = UserFollowResponse.from(user, resolveProfileImageUrl(user.getProfileImageKey()));
            items.add(response);
        }

        UUID nextCursor = null;

        if (hasNext && items.size() > 0) {
            nextCursor = follows.get(follows.size() - 1).getId();
        }

        return new UserFollowPageResponse(
            items,
            nextCursor,
            hasNext
        );
    }

    @Transactional(readOnly = true)
    public UserProfileResponse getPublicProfile(UUID userId) {
        User user = userRepository.findByIdAndDeletedAtIsNull(userId)
            .orElseThrow(() -> new BusinessException(ErrorCode.USER_001));

        return UserProfileResponse.from(user, resolveProfileImageUrl(user.getProfileImageKey()));
    }

    private String resolveProfileImageUrl(String profileImageKey) {
        if (profileImageKey == null || profileImageKey.isBlank()) {
            return null;
        }

        try {
            return presignedDownloadService.createDownloadUrl(profileImageKey).downloadUrl();
        } catch (Exception e) {
            return null;
        }
    }
}
