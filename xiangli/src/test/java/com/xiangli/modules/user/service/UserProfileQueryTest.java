package com.xiangli.modules.user.service;

import com.xiangli.modules.user.dto.UserDTO;
import com.xiangli.modules.user.entity.User;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class UserProfileQueryTest {
    private final IUserService users = mock(IUserService.class);
    private final UserProfileQuery profiles = new UserProfileQuery(users);

    @Test
    void restoresFirstOccurrenceOrderAndSkipsMissingUsers() {
        Set<Long> ids = Set.of(1L, 2L, 3L);
        User first = new User();
        first.setId(1L);
        User second = new User();
        second.setId(2L);
        second.setNickName("Alex");
        second.setIcon("alex.png");
        when(users.listByIds(ids)).thenReturn(List.of(first, second));

        List<UserDTO> result = profiles.inOrder(List.of(2L, 3L, 1L, 2L));

        assertEquals(List.of(2L, 1L), result.stream().map(UserDTO::getId).toList());
        assertEquals("Alex", result.getFirst().getNickName());
        assertEquals("alex.png", result.getFirst().getIcon());
        verify(users).listByIds(ids);
    }

    @Test
    void repeatedAuthorsRequireOnlyOneBatch() {
        User author = new User();
        author.setId(7L);
        when(users.listByIds(Set.of(7L, 8L))).thenReturn(List.of(author));

        var result = profiles.byId(Arrays.asList(7L, null, 8L, 7L));

        assertEquals(Set.of(7L), result.keySet());
        verify(users).listByIds(Set.of(7L, 8L));
        verifyNoMoreInteractions(users);
    }

    @Test
    void skipsDatabaseWhenThereAreNoIds() {
        assertTrue(profiles.inOrder(List.of()).isEmpty());
        assertTrue(profiles.byId(Arrays.asList(null, null)).isEmpty());
        verifyNoInteractions(users);
    }
}
