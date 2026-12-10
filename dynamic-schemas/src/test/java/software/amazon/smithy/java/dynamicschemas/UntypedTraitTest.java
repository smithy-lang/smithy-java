/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package software.amazon.smithy.java.dynamicschemas;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

import java.util.Optional;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.smithy.java.core.schema.Schema;
import software.amazon.smithy.java.core.schema.TraitKey;
import software.amazon.smithy.model.Model;
import software.amazon.smithy.model.node.Node;
import software.amazon.smithy.model.shapes.ShapeId;
import software.amazon.smithy.model.traits.DynamicTrait;
import software.amazon.smithy.model.traits.RequiredTrait;
import software.amazon.smithy.model.traits.StringTrait;
import software.amazon.smithy.model.traits.TraitFactory;

public class UntypedTraitTest {

    private static final TraitKey<DynamicTrait> FOO = TraitKey.get(ShapeId.from("smithy.example#foo"));
    private static final TraitKey<DynamicTrait> BAR = TraitKey.get(ShapeId.from("smithy.example#bar"));
    private static final TraitKey<DynamicTrait> BAZ = TraitKey.get(ShapeId.from("smithy.example#baz"));

    private static Model model;
    private static SchemaConverter converter;

    @BeforeAll
    public static void setup() {
        model = Model.assembler()
                .addUnparsedModel("test.smithy", """
                        $version: "2"
                        namespace smithy.example

                        @trait
                        string foo

                        @trait
                        string bar

                        @trait
                        string baz

                        @foo("target")
                        @bar("target")
                        string MyString

                        structure MyStruct {
                            @foo("member")
                            @baz("member")
                            @required
                            value: MyString
                        }
                        """)
                .assemble()
                .unwrap();
        converter = new SchemaConverter(model);
    }

    private static Schema schema(String name) {
        return converter.getSchema(model.expectShape(ShapeId.from("smithy.example#" + name)));
    }

    private static String value(DynamicTrait trait) {
        return trait.toNode().expectStringNode().getValue();
    }

    @Test
    public void getsEachUntypedTraitOnTarget() {
        var schema = schema("MyString");

        assertThat(schema.getTrait(FOO), instanceOf(DynamicTrait.class));
        assertThat(value(schema.getTrait(FOO)), equalTo("target"));
        assertThat(value(schema.getTrait(BAR)), equalTo("target"));
        assertThat(schema.hasTrait(BAZ), is(false));
    }

    @Test
    public void mergesUntypedMemberAndTargetTraits() {
        var member = schema("MyStruct").member("value");

        assertThat(value(member.getTrait(FOO)), equalTo("member"));
        assertThat(value(member.getTrait(BAR)), equalTo("target"));
        assertThat(value(member.getTrait(BAZ)), equalTo("member"));

        assertThat(value(member.getDirectTrait(FOO)), equalTo("member"));
        assertThat(member.getDirectTrait(BAR), nullValue());
        assertThat(value(member.getDirectTrait(BAZ)), equalTo("member"));

        assertThat(member.getTrait(TraitKey.REQUIRED_TRAIT), instanceOf(RequiredTrait.class));
    }

    @Test
    public void findsTypedTraitsByShapeId() {
        var member = schema("MyStruct").member("value");
        var required = TraitKey.get(RequiredTrait.ID);

        assertThat(member.hasTrait(required), is(true));
        assertThat(member.getTrait(required), instanceOf(DynamicTrait.class));
        assertThat(member.getTrait(required).toShapeId(), equalTo(RequiredTrait.ID));
        assertThat(member.getTrait(required).toNode(), equalTo(Node.objectNode()));
        assertThat(member.getDirectTrait(required).toNode(), equalTo(Node.objectNode()));
        assertThat(schema("MyString").hasTrait(required), is(false));
        assertThat(schema("MyString").getTrait(required), nullValue());
    }

    @Test
    public void shapeIdLookupDoesNotDependOnWhetherTraitHasJavaClass() {
        var modelText = """
                $version: "2"
                namespace smithy.example

                @trait
                string owner

                @owner("target")
                string Owned

                structure Struct {
                    @owner("member")
                    overridden: Owned

                    inherited: Owned
                }
                """;
        var defaultFactory = TraitFactory.createServiceFactory();
        // Simulates a dependency that later adds a Java class for the trait.
        TraitFactory typedFactory = (id, target, value) -> id.equals(OwnerTrait.ID)
                ? Optional.of(new OwnerTrait(value))
                : defaultFactory.createTrait(id, target, value);
        var untypedModel = Model.assembler().addUnparsedModel("a.smithy", modelText).assemble().unwrap();
        var typedModel = Model.assembler()
                .traitFactory(typedFactory)
                .addUnparsedModel("a.smithy", modelText)
                .assemble()
                .unwrap();
        var key = TraitKey.get(OwnerTrait.ID);

        for (var m : new Model[] {untypedModel, typedModel}) {
            var c = new SchemaConverter(m);
            var owned = c.getSchema(m.expectShape(ShapeId.from("smithy.example#Owned")));
            var struct = c.getSchema(m.expectShape(ShapeId.from("smithy.example#Struct")));

            assertThat(owned.getTrait(key).toNode(), equalTo(Node.from("target")));
            assertThat(struct.member("overridden").getTrait(key).toNode(), equalTo(Node.from("member")));
            assertThat(struct.member("overridden").getDirectTrait(key).toNode(), equalTo(Node.from("member")));
            assertThat(struct.member("inherited").getTrait(key).toNode(), equalTo(Node.from("target")));
            assertThat(struct.member("inherited").hasTrait(key), is(true));
            assertThat(struct.member("inherited").getDirectTrait(key), nullValue());
        }

        // Class keys still only find the typed trait.
        var c = new SchemaConverter(typedModel);
        var owned = c.getSchema(typedModel.expectShape(ShapeId.from("smithy.example#Owned")));
        assertThat(owned.getTrait(TraitKey.get(OwnerTrait.class)).getValue(), equalTo("target"));
        assertThat(owned.getTrait(TraitKey.get(DynamicTrait.class)), nullValue());
    }

    private static final class OwnerTrait extends StringTrait {
        static final ShapeId ID = ShapeId.from("smithy.example#owner");

        OwnerTrait(Node value) {
            super(ID, value.expectStringNode().getValue(), value.getSourceLocation());
        }
    }

    @Test
    public void dynamicTraitClassKeyStillReturnsAnUntypedTrait() {
        var member = schema("MyStruct").member("value");
        var trait = member.getTrait(TraitKey.get(DynamicTrait.class));

        assertThat(trait, notNullValue());
        assertThat(trait.toNode(), equalTo(Node.from("member")));
    }
}
