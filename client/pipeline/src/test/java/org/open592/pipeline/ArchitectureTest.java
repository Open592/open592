package org.open592.pipeline;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.Test;

/** Architectural boundary tests enforcing isolation between runtime and pipeline modules. */
public final class ArchitectureTest {

    /** Ensures clean-room runtime modules never depend on pipeline or removed applet APIs. */
    @Test
    public void runtimeModulesDoNotDependOnPipelineOrLegacyApis() {
        JavaClasses classes = new ClassFileImporter().importPackages("org.open592");
        noClasses().that().resideInAPackage("org.open592.runtime..").should().dependOnClassesThat()
                .resideInAnyPackage("org.open592.pipeline..", "java.applet..").check(classes);
    }
}
