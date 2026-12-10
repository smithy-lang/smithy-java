/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.core.schema;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.sameInstance;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.NoSuchElementException;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.DocumentationTrait;
import software.amazon.smithy.model.traits.DynamicTrait;
import software.amazon.smithy.model.traits.RequiredTrait;
import software.amazon.smithy.model.traits.SensitiveTrait;

public class TraitKeyTest {

    private static final ShapeId A = ShapeId.from("smithy.example#a");
    private static final ShapeId B = ShapeId.from("smithy.example#b");
    private static final ShapeId C = ShapeId.from("smithy.example#c");
    private static final TraitKey<DynamicTrait> A_KEY = TraitKey.get(A);
    private static final TraitKey<DynamicTrait> B_KEY = TraitKey.get(B);
    private static final TraitKey<DynamicTrait> C_KEY = TraitKey.get(C);
    private static final TraitKey<DynamicTrait> DYNAMIC_KEY = TraitKey.get(DynamicTrait.class);

    private static DynamicTrait dynamic(ShapeId id, String value) {
        return new DynamicTrait(id, Node.from(value));
    }

    @Test
    public void shapeIdKeysArePooled() {
        assertThat(TraitKey.get(ShapeId.from("smithy.example#a")), sameInstance(A_KEY));
        assertThat(A_KEY, not(sameInstance(B_KEY)));
        assertThat(A_KEY.id, not(equalTo(B_KEY.id)));
        assertThat(A_KEY.id, not(equalTo(DYNAMIC_KEY.id)));
        assertThat(A_KEY.traitClass(), equalTo(DynamicTrait.class));
    }

    @Test
    public void shapeIdKeysAreCreatedOnceAcrossThreads() throws Exception {
        var id = ShapeId.from("smithy.example#concurrentlyCreated");
        var tasks = new ArrayList<Callable<TraitKey<DynamicTrait>>>();
        for (int i = 0; i < 16; i++) {
            tasks.add(() -> TraitKey.get(id));
        }
        try (var executor = Executors.newFixedThreadPool(8)) {
            var keys = new HashSet<TraitKey<DynamicTrait>>();
            for (Future<TraitKey<DynamicTrait>> future : executor.invokeAll(tasks)) {
                keys.add(future.get());
            }
            assertThat(keys.size(), is(1));
        }
    }

    @Test
    public void toStringDescribesKey() {
        assertThat(A_KEY.toString(), equalTo("smithy.example#a"));
        assertThat(TraitKey.REQUIRED_TRAIT.toString(), equalTo(RequiredTrait.class.getName()));
    }

    @Test
    public void getsEachUntypedTraitByShapeId() {
        var a = dynamic(A, "a");
        var b = dynamic(B, "b");
        var schema = Schema.createString(ShapeId.from("smithy.example#S"), a, new SensitiveTrait(), b);

        assertThat(schema.getTrait(A_KEY), sameInstance(a));
        assertThat(schema.getTrait(B_KEY), sameInstance(b));
        assertThat(schema.hasTrait(A_KEY), is(true));
        assertThat(schema.hasTrait(B_KEY), is(true));
        assertThat(schema.hasTrait(C_KEY), is(false));
        assertThat(schema.getTrait(C_KEY), nullValue());
        assertThat(schema.getDirectTrait(A_KEY), sameInstance(a));
        assertThat(schema.hasTrait(TraitKey.SENSITIVE_TRAIT), is(true));
    }

    @Test
    public void dynamicTraitClassKeyStillReturnsLastUntypedTrait() {
        var a = dynamic(A, "a");
        var b = dynamic(B, "b");

        assertThat(Schema.createString(ShapeId.from("smithy.example#S"), a, b).getTrait(DYNAMIC_KEY), sameInstance(b));
        assertThat(Schema.createString(ShapeId.from("smithy.example#S"), b, a).getTrait(DYNAMIC_KEY), sameInstance(a));
        assertThat(Schema.createString(ShapeId.from("smithy.example#S")).getTrait(DYNAMIC_KEY), nullValue());
    }

    @Test
    public void shapeIdKeysFindTypedTraitsAsDynamicTraits() {
        var docs = new DocumentationTrait("hi");
        var schema = Schema.createString(ShapeId.from("smithy.example#S"), docs, new RequiredTrait());
        var docsKey = TraitKey.get(DocumentationTrait.ID);
        var requiredKey = TraitKey.get(RequiredTrait.ID);

        assertThat(schema.hasTrait(docsKey), is(true));
        assertThat(schema.hasTrait(requiredKey), is(true));
        assertDynamic(schema.getTrait(docsKey), DocumentationTrait.ID, Node.from("hi"));
        assertDynamic(schema.getTrait(requiredKey), RequiredTrait.ID, Node.objectNode());
        assertDynamic(schema.getDirectTrait(docsKey), DocumentationTrait.ID, Node.from("hi"));
        assertDynamic(schema.expectTrait(docsKey), DocumentationTrait.ID, Node.from("hi"));

        // Class keys are unaffected and still return the typed trait.
        assertThat(schema.getTrait(TraitKey.DOCUMENTATION_TRAIT), sameInstance(docs));
        assertThat(schema.hasTrait(TraitKey.DOCUMENTATION_TRAIT), is(true));
        assertThat(schema.getTrait(DYNAMIC_KEY), nullValue());
        assertThat(schema.hasTrait(DYNAMIC_KEY), is(false));
        assertThat(schema.hasTrait(TraitKey.SENSITIVE_TRAIT), is(false));
    }

    @Test
    public void shapeIdLookupIsTheSameWhetherOrNotTraitIsTyped() {
        var typed = Schema.createString(ShapeId.from("smithy.example#S"), new DocumentationTrait("hi"));
        var untyped = Schema.createString(
                ShapeId.from("smithy.example#S"),
                new DynamicTrait(DocumentationTrait.ID, Node.from("hi")));
        var key = TraitKey.get(DocumentationTrait.ID);

        assertThat(typed.hasTrait(key), is(true));
        assertThat(untyped.hasTrait(key), is(true));
        assertThat(typed.getTrait(key).toNode(), equalTo(untyped.getTrait(key).toNode()));
        assertThat(typed.getTrait(key).toShapeId(), equalTo(untyped.getTrait(key).toShapeId()));
    }

    @Test
    public void typedMemberTraitsTakePrecedenceOverTargetTraitsForShapeIdKeys() {
        var key = TraitKey.get(DocumentationTrait.ID);
        var typedTarget = Schema.createString(ShapeId.from("smithy.example#S"), new DocumentationTrait("target"));
        var untypedTarget = Schema.createString(
                ShapeId.from("smithy.example#S"),
                new DynamicTrait(DocumentationTrait.ID, Node.from("target")),
                dynamic(A, "target"));
        var bare = Schema.createString(ShapeId.from("smithy.example#Bare"));
        var struct = Schema.structureBuilder(ShapeId.from("smithy.example#Struct"))
                .putMember("typedOverTyped", typedTarget, new DocumentationTrait("member"))
                .putMember("typedOverUntyped", untypedTarget, new DocumentationTrait("member"))
                .putMember("untypedOverTyped",
                        typedTarget,
                        new DynamicTrait(DocumentationTrait.ID, Node.from("member")))
                .putMember("inheritsTyped", typedTarget)
                .putMember("inheritsTypedWithOtherTraits", typedTarget, new SensitiveTrait())
                .putMember("typedOnMember", bare, new DocumentationTrait("member"))
                .build();

        for (var name : new String[] {"typedOverTyped", "typedOverUntyped", "untypedOverTyped"}) {
            var member = struct.member(name);
            assertDynamic(member.getTrait(key), DocumentationTrait.ID, Node.from("member"));
            assertDynamic(member.getDirectTrait(key), DocumentationTrait.ID, Node.from("member"));
            assertThat(member.hasTrait(key), is(true));
        }

        // Overriding a target's untyped trait doesn't affect the target's other untyped traits.
        assertThat(struct.member("typedOverUntyped").getTrait(A_KEY).toNode(), equalTo(Node.from("target")));

        for (var name : new String[] {"inheritsTyped", "inheritsTypedWithOtherTraits"}) {
            var member = struct.member(name);
            assertDynamic(member.getTrait(key), DocumentationTrait.ID, Node.from("target"));
            assertThat(member.hasTrait(key), is(true));
            assertThat(member.getDirectTrait(key), nullValue());
        }

        var typedOnMember = struct.member("typedOnMember");
        assertDynamic(typedOnMember.getTrait(key), DocumentationTrait.ID, Node.from("member"));
        assertDynamic(typedOnMember.getDirectTrait(key), DocumentationTrait.ID, Node.from("member"));
        assertThat(bare.getTrait(key), nullValue());
        assertThat(bare.hasTrait(key), is(false));
    }

    private static void assertDynamic(DynamicTrait trait, ShapeId id, Node value) {
        assertThat(trait, instanceOf(DynamicTrait.class));
        assertThat(trait.toShapeId(), equalTo(id));
        assertThat(trait.toNode(), equalTo(value));
    }

    @Test
    public void expectTraitReportsShapeId() {
        var schema = Schema.createString(ShapeId.from("smithy.example#S"));
        var e = assertThrows(NoSuchElementException.class, () -> schema.expectTrait(A_KEY));

        assertThat(e.getMessage(), containsString("smithy.example#a"));
    }

    @Test
    public void memberTraitsTakePrecedenceOverTargetTraits() {
        var targetA = dynamic(A, "target");
        var targetB = dynamic(B, "target");
        var memberA = dynamic(A, "member");
        var memberC = dynamic(C, "member");
        var target = Schema.createString(ShapeId.from("smithy.example#S"), targetA, targetB);
        var struct = Schema.structureBuilder(ShapeId.from("smithy.example#Struct"))
                .putMember("m", target, memberA, memberC)
                .build();

        assertMergedTraits(struct.member("m"), targetB, memberA, memberC);
    }

    @Test
    public void memberTraitsTakePrecedenceOverBuilderTargetTraits() {
        var targetA = dynamic(A, "target");
        var targetB = dynamic(B, "target");
        var memberA = dynamic(A, "member");
        var memberC = dynamic(C, "member");
        var targetBuilder = Schema.structureBuilder(ShapeId.from("smithy.example#Target"), targetA, targetB);
        var struct = Schema.structureBuilder(ShapeId.from("smithy.example#Struct"))
                .putMember("m", targetBuilder, memberA, memberC)
                .build();
        targetBuilder.build();

        assertMergedTraits(struct.member("m"), targetB, memberA, memberC);
    }

    private static void assertMergedTraits(
            Schema member,
            DynamicTrait targetB,
            DynamicTrait memberA,
            DynamicTrait memberC
    ) {
        assertThat(member.getTrait(A_KEY), sameInstance(memberA));
        assertThat(member.getTrait(B_KEY), sameInstance(targetB));
        assertThat(member.getTrait(C_KEY), sameInstance(memberC));

        assertThat(member.getDirectTrait(A_KEY), sameInstance(memberA));
        assertThat(member.getDirectTrait(B_KEY), nullValue());
        assertThat(member.getDirectTrait(C_KEY), sameInstance(memberC));

        // Same as before: the member's last untyped trait replaces the target's under the DynamicTrait class key.
        assertThat(member.getTrait(DYNAMIC_KEY), sameInstance(memberC));
        assertThat(member.getDirectTrait(DYNAMIC_KEY), sameInstance(memberC));
    }
}
