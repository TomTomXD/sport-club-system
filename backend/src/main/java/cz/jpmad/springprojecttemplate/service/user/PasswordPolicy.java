package cz.jpmad.springprojecttemplate.service.user;

/** Policy for newly set passwords and the BCrypt input boundary used during login. */
public final class PasswordPolicy {
    private static final int MIN_CHARACTERS = 6;
    private static final int BCRYPT_MAX_BYTES = 72;

    private PasswordPolicy() {}

    public static boolean validNewPassword(CharSequence value) {
        return value != null
                && enoughCharacters(value)
                && value.codePoints().anyMatch(character -> !Character.isWhitespace(character))
                && fitsBcrypt(value);
    }

    public static boolean enoughCharacters(CharSequence value) {
        return Character.codePointCount(value, 0, value.length()) >= MIN_CHARACTERS;
    }

    public static boolean fitsBcrypt(CharSequence value) {
        if (value.length() > BCRYPT_MAX_BYTES) {
            return false;
        }
        int bytes = 0;
        for (int index = 0; index < value.length();) {
            int character = Character.codePointAt(value, index);
            if (character >= Character.MIN_SURROGATE && character <= Character.MAX_SURROGATE) {
                return false;
            }
            if (character < 0x80) {
                bytes++;
            } else if (character < 0x800) {
                bytes += 2;
            } else if (Character.isBmpCodePoint(character)) {
                bytes += 3;
            } else {
                bytes += 4;
            }
            if (bytes > BCRYPT_MAX_BYTES) {
                return false;
            }
            index += Character.charCount(character);
        }
        return true;
    }
}
