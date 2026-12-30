package com.example.orders.auth;

import com.example.orders.common.error.InvalidRequestException;

import java.util.Locale;

/**
 * Política mínima de senha para o módulo próprio: 12–128 caracteres, ao menos
 * uma letra e um dígito, sem conter o e-mail ou o nome. Em produção, combine
 * com verificação de senhas vazadas (ex.: k-anonymity do HIBP).
 */
public final class PasswordPolicy {

    public static final int MIN_LENGTH = 12;
    public static final int MAX_LENGTH = 128;

    private PasswordPolicy() {
    }

    public static void validate(String password, String email, String name) {
        if (password == null || password.length() < MIN_LENGTH || password.length() > MAX_LENGTH) {
            throw new InvalidRequestException("WEAK_PASSWORD",
                    "A senha deve ter entre " + MIN_LENGTH + " e " + MAX_LENGTH + " caracteres.");
        }
        if (!password.matches(".*[A-Za-z].*") || !password.matches(".*\\d.*")) {
            throw new InvalidRequestException("WEAK_PASSWORD",
                    "A senha deve conter ao menos uma letra e um número.");
        }
        String lower = password.toLowerCase(Locale.ROOT);
        if (email != null) {
            String localPart = email.toLowerCase(Locale.ROOT);
            int at = localPart.indexOf('@');
            if (at > 0) {
                localPart = localPart.substring(0, at);
            }
            if (localPart.length() >= 3 && lower.contains(localPart)) {
                throw new InvalidRequestException("WEAK_PASSWORD",
                        "A senha não pode conter o seu e-mail.");
            }
        }
        if (name != null) {
            for (String token : name.toLowerCase(Locale.ROOT).split("\\s+")) {
                if (token.length() >= 3 && lower.contains(token)) {
                    throw new InvalidRequestException("WEAK_PASSWORD",
                            "A senha não pode conter o seu nome.");
                }
            }
        }
    }
}
