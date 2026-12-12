package cz.jpmad.springprojecttemplate.service.user;

import org.junit.jupiter.api.Test;

import java.nio.CharBuffer;

import static org.assertj.core.api.Assertions.assertThat;

class PasswordPolicyTests {
    @Test
    void countsUnicodeCodePointsForTheMinimumWithoutTrimmingThePassword() {
        assertThat(PasswordPolicy.validNewPassword("🔒".repeat(5))).isFalse();
        assertThat(PasswordPolicy.validNewPassword("🔒".repeat(6))).isTrue();
        assertThat(PasswordPolicy.validNewPassword("      ")).isFalse();
        assertThat(PasswordPolicy.validNewPassword("  abc ")).isTrue();
    }

    @Test
    void appliesTheBcryptBoundaryToEveryUtf8CharacterWidth() {
        for (String password : new String[]{
                "a".repeat(72), "ř".repeat(36), "漢".repeat(24), "🔒".repeat(18),
                "ař漢🔒" + "x".repeat(62)}) {
            assertThat(PasswordPolicy.validNewPassword(password)).isTrue();
            assertThat(PasswordPolicy.validNewPassword(password + "a")).isFalse();
        }
    }

    @Test
    void validatesConsoleBuffersWithoutConsumingOrChangingThem() {
        char[] input = "🔒átest!".toCharArray();
        CharBuffer buffer = CharBuffer.wrap(input);
        assertThat(PasswordPolicy.validNewPassword(buffer)).isTrue();
        assertThat(buffer.position()).isZero();
        assertThat(input).containsExactly("🔒átest!".toCharArray());
        assertThat(PasswordPolicy.validNewPassword(CharBuffer.wrap(new char[]{'a', 'b', 'c', 'd', 'e', 0xD800})))
                .isFalse();
    }
}
