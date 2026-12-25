package com.boocord.music.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.boocord.music.model.Song;
import java.util.List;
import org.junit.jupiter.api.Test;

class DatabaseServiceTest {
  @Test
  void damagedQueueEntriesDoNotDiscardTheirNeighbors() {
    var queue = DatabaseService.parseSongList("""
        [{"id":1,"path":"/a"},42,null,{"id":"invalid"},{"id":2,"path":"/b","automatic":true}]
        """);
    assertEquals(List.of(1, 2), queue.stream().map(Song::id).toList());
    assertEquals(List.of(false, true), queue.stream().map(Song::automatic).toList());
    assertTrue(DatabaseService.parseSongList("[]").isEmpty());
    assertTrue(DatabaseService.parseSongList("[").isEmpty());
  }
}
