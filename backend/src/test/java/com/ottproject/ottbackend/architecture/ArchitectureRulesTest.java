package com.ottproject.ottbackend.architecture;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;
import static com.tngtech.archunit.library.freeze.FreezingArchRule.freeze;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 계층 규칙 검사. 컴파일된 클래스의 의존 관계를 읽으므로 import 없이 쓴 의존도 잡는다.
 *
 * 엔티티 setter 규칙만 기존 위반을 허용한다(freeze).
 * - 허용 목록은 src/test/resources/archunit 에 있고, 목록에 없는 엔티티가 setter 를 열면 실패한다.
 * - 엔티티에서 setter 를 없애면 목록에서 그 줄을 손으로 지운다. 남겨 두면 실패한다.
 * - 새 위반을 통과시키려고 목록에 줄을 더하지 않는다.
 */
class ArchitectureRulesTest {

    private static final String CONTROLLER = "com.ottproject.ottbackend.controller..";
    private static final String SERVICE = "com.ottproject.ottbackend.service..";
    private static final String REPOSITORY = "com.ottproject.ottbackend.repository..";
    private static final String MYBATIS = "com.ottproject.ottbackend.mybatis..";
    private static final String ENTITY = "com.ottproject.ottbackend.entity..";

    private static JavaClasses classes;

    @BeforeAll
    static void importProductionClasses() {
        classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.ottproject.ottbackend");
    }

    /** static 이라 놓아 주지 않으면 전체 테스트가 끝날 때까지 남아, 같은 JVM 에서 도는 다른 테스트의 메모리가 모자란다. */
    @AfterAll
    static void releaseImportedClasses() {
        classes = null;
    }

    @Test
    @DisplayName("Controller 는 Repository 와 MyBatis 매퍼를 직접 쓰지 않는다")
    void controllersDoNotAccessPersistence() {
        noClasses()
                .that()
                .resideInAPackage(CONTROLLER)
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage(REPOSITORY, MYBATIS)
                .because("DB 접근은 트랜잭션 경계가 있는 Service 를 거친다")
                .check(classes);
    }

    @Test
    @DisplayName("Controller 는 엔티티를 다루지 않는다")
    void controllersDoNotUseEntities() {
        noClasses()
                .that()
                .resideInAPackage(CONTROLLER)
                .should()
                .dependOnClassesThat()
                .resideInAPackage(ENTITY)
                .orShould(callMethodsReturningEntities())
                .because("Service 가 DTO 로 바꿔 넘긴다. 엔티티가 응답에 실리면 내부 필드가 노출된다")
                .check(classes);
    }

    @Test
    @DisplayName("하위 계층은 상위 계층을 모른다 (Controller → Service → Repository·MyBatis → Entity)")
    void lowerLayersDoNotDependOnUpperLayers() {
        layeredArchitecture()
                .consideringOnlyDependenciesInLayers()
                .layer("Controller")
                .definedBy(CONTROLLER)
                .layer("Service")
                .definedBy(SERVICE)
                .layer("Repository") // MyBatis 와 한 계층으로 묶으면 한쪽 패키지가 비어도 실패하지 않는다
                .definedBy(REPOSITORY)
                .layer("MyBatis")
                .definedBy(MYBATIS)
                .layer("Entity")
                .definedBy(ENTITY)
                .whereLayer("Controller")
                .mayNotBeAccessedByAnyLayer()
                .whereLayer("Service")
                .mayOnlyBeAccessedByLayers("Controller")
                .whereLayer("Repository")
                .mayOnlyBeAccessedByLayers("Controller", "Service", "MyBatis") // Controller 의 직접 접근은 위 테스트가 막는다
                .whereLayer("MyBatis")
                .mayOnlyBeAccessedByLayers("Controller", "Service", "Repository")
                .check(classes);
    }

    @Test
    @DisplayName("새 엔티티는 public setter 를 열지 않는다")
    void entitiesDoNotExposeSetters() {
        // 상태는 이름이 있는 메서드로 바꾼다. setter 가 열려 있으면 어디서든 규칙을 건너뛴다.
        freeze(noClasses()
                        .that()
                        .resideInAPackage(ENTITY)
                        .should(havePublicSetters())
                        .as("entities should not have public setters")) // 허용 목록을 찾는 이름이라 바꾸지 않는다
                .check(classes);
    }

    /**
     * 엔티티를 받아 ResponseEntity<?> 나 Object 로 바로 돌려주는 코드를 잡는다.
     * 호출한 메서드의 반환 타입은 의존으로 세지 않아 dependOnClassesThat 만으로는 통과한다.
     * 선언된 반환 타입만 보므로, 반환값을 쓰지 않아도 실패하고 Object 나 DTO 필드에 담긴 엔티티는 놓친다.
     */
    private static ArchCondition<JavaClass> callMethodsReturningEntities() {
        return new ArchCondition<>("call methods returning entities") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                javaClass.getCodeUnitAccessesFromSelf().forEach(access -> {
                    boolean found = access.getTarget().resolveMember().stream()
                            .flatMap(method -> method.getReturnType().getAllInvolvedRawTypes().stream())
                            .anyMatch(JavaClass.Predicates.resideInAPackage(ENTITY));
                    events.add(new SimpleConditionEvent(access, found, access.getDescription() + " returns an entity"));
                });
            }
        };
    }

    /** 위반을 필드마다가 아니라 클래스마다 한 줄로 남긴다. 그래야 허용 목록이 엔티티 목록이 된다. */
    private static ArchCondition<JavaClass> havePublicSetters() {
        return new ArchCondition<>("have public setters") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                boolean found = javaClass.getAllMethods().stream()
                        .anyMatch(method -> method.getModifiers().contains(JavaModifier.PUBLIC)
                                && method.getName().matches("set[A-Z].*")
                                && method.getRawParameterTypes().size() == 1);
                events.add(new SimpleConditionEvent(javaClass, found, javaClass.getName() + " has public setters"));
            }
        };
    }
}
