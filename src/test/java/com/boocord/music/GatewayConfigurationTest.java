package com.boocord.music;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.lang.reflect.Field;
import java.util.EnumSet;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;
import org.junit.jupiter.api.Test;

class GatewayConfigurationTest {
  @Test
  void subscribesOnlyToGuildsAndVoiceAndKeepsVoiceMembers() throws ReflectiveOperationException {
    JDABuilder builder = BoocordMusicApplication.gatewayBuilder("offline");

    int implicitGuilds = 1;
    assertEquals(implicitGuilds | GatewayIntent.GUILD_VOICE_STATES.getRawValue(), setting(builder, "intents"));
    assertEquals(EnumSet.of(CacheFlag.VOICE_STATE), setting(builder, "cacheFlags"));
    assertSame(MemberCachePolicy.VOICE, setting(builder, "memberCachePolicy"));
  }

  // JDABuilder has no public getters for these settings, and build() starts a Discord login.
  private static Object setting(JDABuilder builder, String name) throws ReflectiveOperationException {
    Field field = JDABuilder.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(builder);
  }
}
