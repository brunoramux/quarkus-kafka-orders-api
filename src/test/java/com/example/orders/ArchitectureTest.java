package com.example.orders;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices;

/**
 * Regras de arquitetura do monólito modular: dependências entre módulos
 * (pacotes de primeiro nível) devem ser acíclicas e respeitar as camadas
 * genéricas (common, outbox, messaging, notification, reporting, inventory).
 */
@AnalyzeClasses(packages = "com.example.orders", importOptions = com.tngtech.archunit.core.importer.ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {

    @ArchTest
    static final ArchRule modulosLivresDeCiclos = slices()
            .matching("com.example.orders.(*)..")
            .should().beFreeOfCycles();

    @ArchTest
    static final ArchRule commonNaoDependeDeDominios = noClasses()
            .that().resideInAPackage("..common..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..product..", "..inventory..", "..order..", "..reporting..", "..payment..",
                    "..auth..", "..customer..", "..outbox..", "..notification..", "..audit..", "..messaging..");

    @ArchTest
    static final ArchRule reportingNaoDependeDeEntidadesDeOutrosModulos = noClasses()
            .that().resideInAPackage("..reporting..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..order..", "..product..", "..inventory..", "..payment..", "..customer..");

    @ArchTest
    static final ArchRule inventoryNaoDependeDePedidosOuPagamentos = noClasses()
            .that().resideInAPackage("..inventory..")
            .should().dependOnClassesThat().resideInAnyPackage("..order..", "..payment..", "..product..");

    @ArchTest
    static final ArchRule authNaoDependeDeDominiosDeNegocio = noClasses()
            .that().resideInAPackage("..auth..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..order..", "..payment..", "..product..", "..inventory..", "..reporting..");

    @ArchTest
    static final ArchRule outboxNaoDependeDeDominios = noClasses()
            .that().resideInAPackage("..outbox..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..order..", "..payment..", "..product..", "..inventory..", "..auth..", "..customer..");

    @ArchTest
    static final ArchRule notificationNaoDependeDeDominios = noClasses()
            .that().resideInAPackage("..notification..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "..order..", "..payment..", "..product..", "..inventory..", "..auth..", "..customer..");
}
