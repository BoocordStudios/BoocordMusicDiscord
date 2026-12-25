package com.boocord.music.model;

public record Song(
    Integer id,
    String name,
    String artistName,
    String nickname,
    String moodName,
    String albumName,
    String path,
    String streamUrl,
    String thumbnail,
    String thumbnailUrl,
    String lyrics,
    boolean automatic
) {
  public Song(Integer id, String name, String artistName, String nickname, String moodName,
      String albumName, String path, String streamUrl, String thumbnail, String thumbnailUrl, String lyrics) {
    this(id, name, artistName, nickname, moodName, albumName, path, streamUrl, thumbnail, thumbnailUrl,
        lyrics, false);
  }

  public Song withAutomatic(boolean value) {
    return automatic == value ? this : new Song(id, name, artistName, nickname, moodName, albumName,
        path, streamUrl, thumbnail, thumbnailUrl, lyrics, value);
  }
}
