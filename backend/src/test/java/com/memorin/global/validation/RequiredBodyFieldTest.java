package com.memorin.global.validation;

import com.memorin.domain.auth.controller.AuthController;
import com.memorin.domain.auth.jwt.JwtAuthenticationFilter;
import com.memorin.domain.auth.jwt.JwtTokenProvider;
import com.memorin.domain.auth.service.AuthService;
import com.memorin.domain.chat_rooms.controller.ChatRoomController;
import com.memorin.domain.chat_rooms.service.ChatRoomService;
import com.memorin.domain.fcm_token.controller.FcmTokenController;
import com.memorin.domain.fcm_token.service.FcmTokenService;
import com.memorin.global.config.RestAccessDeniedHandler;
import com.memorin.global.config.RestAuthenticationEntryPoint;
import com.memorin.global.config.SecurityConfig;
import com.memorin.global.exception.UserDetailsImpl;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.UUID;

import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #347: 필수 값이 빠진 요청은 서비스까지 내려가 NPE(500)가 나는 대신 400으로 끝나야 한다.
 */
@WebMvcTest({AuthController.class, FcmTokenController.class, ChatRoomController.class})
@Import({SecurityConfig.class, JwtAuthenticationFilter.class,
    RestAuthenticationEntryPoint.class, RestAccessDeniedHandler.class})
class RequiredBodyFieldTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private AuthService authService;

    @MockitoBean
    private FcmTokenService fcmTokenService;

    @MockitoBean
    private ChatRoomService chatRoomService;

    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "/auth/refresh          | {}",
        "/auth/refresh          | {\"refreshToken\":\"\"}",
        "/api/fcm/token         | {\"token\":\"t\"}",
        "/api/fcm/token         | {\"deviceType\":\"WEB\"}",
        "/api/chat-rooms/direct | {}",
    })
    void 필수_값이_없으면_서비스를_부르지_않고_400이다(String path, String body) throws Exception {
        mockMvc.perform(post(path)
                .contentType(MediaType.APPLICATION_JSON).content(body)
                .with(user(principal())))
            .andExpect(status().isBadRequest())
            .andExpect(jsonPath("$.error.code").value("COMMON_002"));

        verifyNoInteractions(authService, fcmTokenService, chatRoomService);
    }

    private UserDetails principal() {
        UserDetailsImpl userDetails = mock(UserDetailsImpl.class);
        given(userDetails.getUserId()).willReturn(UUID.randomUUID());
        given(userDetails.getAuthorities()).willReturn(null);
        return userDetails;
    }
}
