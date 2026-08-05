package com.javaagentharness.tools;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class BashExitSemanticsTest {

    @Test
    void grepExitOneIsBenign() {
        assertThat(BashExitSemantics.isBenignNonZero("grep -rn '@Select' src/", 1)).isTrue();
        assertThat(BashExitSemantics.isBenignNonZero("grep foo bar", 0)).isFalse();
        assertThat(BashExitSemantics.isBenignNonZero("grep foo bar", 2)).isFalse();
    }

    @Test
    void diffAndTestExitOneAreBenign() {
        assertThat(BashExitSemantics.isBenignNonZero("diff a.txt b.txt", 1)).isTrue();
        assertThat(BashExitSemantics.isBenignNonZero("test -f missing", 1)).isTrue();
        assertThat(BashExitSemantics.isBenignNonZero("[ -f missing ]", 1)).isTrue();
    }

    @Test
    void mvnNonZeroIsNeverBenign() {
        assertThat(BashExitSemantics.isBenignNonZero("mvn test", 1)).isFalse();
        assertThat(BashExitSemantics.isBenignNonZero("mvn package", 2)).isFalse();
    }

    @Test
    void extractVerbSkipsCdAndPipes() {
        assertThat(BashExitSemantics.extractVerb("cd .. && mvn compile 2>&1 | head -50"))
                .isEqualTo("mvn");
        assertThat(BashExitSemantics.extractVerb("grep -rn pattern src/")).isEqualTo("grep");
    }

    @Test
    void extractExitOwningVerbTakesPipeRight() {
        assertThat(BashExitSemantics.extractExitOwningVerb("printf 'hello\\n' | grep nomatch"))
                .isEqualTo("grep");
        assertThat(BashExitSemantics.isBenignNonZero("printf 'hello\\n' | grep nomatch", 1))
                .isTrue();
    }

    @Test
    void exploratoryVerbsIncludeGrepNotMvn() {
        assertThat(BashExitSemantics.isExploratoryVerb("grep")).isTrue();
        assertThat(BashExitSemantics.isExploratoryVerb("kubectl")).isTrue();
        assertThat(BashExitSemantics.isExploratoryVerb("mvn")).isFalse();
        assertThat(BashExitSemantics.isExploratoryVerb("npm")).isFalse();
    }

    @Test
    void benignExitNoteMentionsGrepSemantics() {
        String note = BashExitSemantics.benignExitNote("grep foo bar", 1);
        assertThat(note).contains("exit=1");
        assertThat(note).contains("grep");
        assertThat(note).contains("未找到匹配");
    }
}
