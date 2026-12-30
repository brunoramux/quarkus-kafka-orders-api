package com.example.orders.auth;

import io.quarkus.mailer.Mail;
import io.quarkus.mailer.Mailer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Envio dos e-mails do módulo de autenticação própria. Falhas de SMTP são
 * registradas sem vazar token/senha e não desfazem o cadastro/solicitação
 * (o usuário pode solicitar reenvio).
 */
@ApplicationScoped
public class AuthEmailService {

    private static final Logger LOG = Logger.getLogger(AuthEmailService.class);

    private final Mailer mailer;
    private final String verifyUrlBase;
    private final String resetUrlBase;

    @Inject
    public AuthEmailService(Mailer mailer,
                            @ConfigProperty(name = "app.auth.verify-email-url") String verifyUrlBase,
                            @ConfigProperty(name = "app.auth.reset-password-url") String resetUrlBase) {
        this.mailer = mailer;
        this.verifyUrlBase = verifyUrlBase;
        this.resetUrlBase = resetUrlBase;
    }

    public void sendVerification(String to, String name, String rawToken) {
        String body = """
                Olá, %s!

                Confirme seu e-mail para ativar sua conta acessando o link abaixo:
                %s%s

                Se você não criou esta conta, ignore esta mensagem.
                """.formatted(name, verifyUrlBase, rawToken);
        send(to, "Confirme seu e-mail", body);
    }

    public void sendPasswordReset(String to, String name, String rawToken) {
        String body = """
                Olá, %s!

                Recebemos uma solicitação para redefinir sua senha. Use o link abaixo (uso único):
                %s%s

                O link expira em poucos minutos. Se você não solicitou a alteração, ignore esta mensagem.
                """.formatted(name, resetUrlBase, rawToken);
        send(to, "Redefinição de senha", body);
    }

    public void sendPasswordChanged(String to, String name) {
        String body = """
                Olá, %s!

                Sua senha foi alterada e todas as sessões ativas foram encerradas.
                Se você não reconhece esta ação, entre em contato com o suporte imediatamente.
                """.formatted(name);
        send(to, "Sua senha foi alterada", body);
    }

    private void send(String to, String subject, String body) {
        try {
            mailer.send(Mail.withText(to, subject, body));
        } catch (RuntimeException e) {
            // Não logamos o destinatário nem o corpo (contêm token/dados pessoais).
            LOG.errorf(e, "Falha ao enviar e-mail de autenticação assunto=%s", subject);
        }
    }
}
