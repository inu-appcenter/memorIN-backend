package com.memorin.domain.chat_rooms.dto.request;

import jakarta.validation.constraints.NotNull;

import java.util.UUID;

public record CreateDirectRoomRequest(

    @NotNull
    UUID targetUserId

) {
}
