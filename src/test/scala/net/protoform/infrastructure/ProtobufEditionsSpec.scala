package net.protoform.infrastructure

import com.google.protobuf.{DescriptorProtos, Descriptors, DynamicMessage}
import com.google.protobuf.util.JsonFormat
import net.protoform.application.FormSchemaService
import net.protoform.infrastructure.reflection.ProtobufSchemaConverter
import org.scalatest.funsuite.AnyFunSuite
import org.scalatest.matchers.should.Matchers

class ProtobufEditionsSpec extends AnyFunSuite with Matchers {

  private val formService = new FormSchemaService()

  private def buildEditionMessage(edition: DescriptorProtos.Edition, fileName: String): Descriptors.Descriptor = {
    val implicitFeatures = DescriptorProtos.FeatureSet.newBuilder()
      .setFieldPresence(DescriptorProtos.FeatureSet.FieldPresence.IMPLICIT)
      .build()
    val requiredFeatures = DescriptorProtos.FeatureSet.newBuilder()
      .setFieldPresence(DescriptorProtos.FeatureSet.FieldPresence.LEGACY_REQUIRED)
      .build()

    val explicitField = DescriptorProtos.FieldDescriptorProto.newBuilder()
      .setName("explicit_note")
      .setNumber(1)
      .setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_STRING)
      .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)
      .build()

    val implicitField = DescriptorProtos.FieldDescriptorProto.newBuilder()
      .setName("implicit_count")
      .setNumber(2)
      .setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_INT32)
      .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)
      .setOptions(DescriptorProtos.FieldOptions.newBuilder().setFeatures(implicitFeatures))
      .build()

    val requiredField = DescriptorProtos.FieldDescriptorProto.newBuilder()
      .setName("required_id")
      .setNumber(3)
      .setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_STRING)
      .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)
      .setOptions(DescriptorProtos.FieldOptions.newBuilder().setFeatures(requiredFeatures))
      .build()

    val msgProto = DescriptorProtos.DescriptorProto.newBuilder()
      .setName("EditionSample")
      .addField(explicitField)
      .addField(implicitField)
      .addField(requiredField)
      .build()

    val fdProto = DescriptorProtos.FileDescriptorProto.newBuilder()
      .setName(fileName)
      .setPackage("test.editions")
      .setSyntax("editions")
      .setEdition(edition)
      .addMessageType(msgProto)
      .build()

    val fd = Descriptors.FileDescriptor.buildFrom(fdProto, Array.empty)
    fd.findMessageTypeByName("EditionSample")
  }

  test("Edition 2023 descriptors map EXPLICIT, IMPLICIT, and LEGACY_REQUIRED presence accurately") {
    val desc = buildEditionMessage(DescriptorProtos.Edition.EDITION_2023, "edition_2023.proto")
    val msgType = ProtobufSchemaConverter.convertMessageType(desc)
    val fields = msgType.fields()

    fields.find(_.name == "explicit_note").exists(f => f.isOptional && !f.isRequired) shouldBe true
    fields.find(_.name == "implicit_count").exists(f => !f.isOptional && !f.isRequired) shouldBe true
    fields.find(_.name == "required_id").exists(f => f.isRequired && !f.isOptional) shouldBe true

    val defaultJson = formService.generateDefaultJsonForMessage(msgType, includeDefaultFields = true)
    defaultJson should not include "explicit_note"
    defaultJson should include(""""implicit_count": 0""")
    defaultJson should include(""""required_id": """"")

    val builder = DynamicMessage.newBuilder(desc)
    noException should be thrownBy JsonFormat.parser().merge(defaultJson, builder)
  }

  test("Edition 2024 descriptors map EXPLICIT, IMPLICIT, and LEGACY_REQUIRED presence accurately") {
    val desc = buildEditionMessage(DescriptorProtos.Edition.EDITION_2024, "edition_2024.proto")
    val msgType = ProtobufSchemaConverter.convertMessageType(desc)
    val fields = msgType.fields()

    fields.find(_.name == "explicit_note").exists(f => f.isOptional && !f.isRequired) shouldBe true
    fields.find(_.name == "implicit_count").exists(f => !f.isOptional && !f.isRequired) shouldBe true
    fields.find(_.name == "required_id").exists(f => f.isRequired && !f.isOptional) shouldBe true

    val defaultJson = formService.generateDefaultJsonForMessage(msgType, includeDefaultFields = true)
    defaultJson should not include "explicit_note"
    defaultJson should include(""""implicit_count": 0""")
    defaultJson should include(""""required_id": """"")

    val builder = DynamicMessage.newBuilder(desc)
    noException should be thrownBy JsonFormat.parser().merge(defaultJson, builder)
  }
}
