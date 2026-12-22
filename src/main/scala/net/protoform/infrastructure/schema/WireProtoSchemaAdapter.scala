package net.protoform.infrastructure.schema

import com.google.protobuf.DescriptorProtos
import com.squareup.wire.schema.{
  EnumType => WireEnumType,
  Field => WireField,
  Location => WireLocation,
  MessageType => WireMessageType,
  ProtoFile => WireProtoFile,
  ProtoType => WireProtoType,
  Schema => WireSchema,
  SchemaLoader,
  Service => WireService
}
import net.protoform.core.error.DomainError
import net.protoform.core.schema.ServiceSchema
import net.protoform.infrastructure.reflection.ProtobufSchemaConverter
import net.protoform.ports.schema.ProtoSourceParserPort

import java.nio.charset.StandardCharsets
import java.nio.file.{FileSystems, Files, Path}
import scala.collection.mutable.ListBuffer
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/**
 * Pure-JVM `.proto` parser & linker backed by Square Wire (`wire-schema-jvm`).
 * Requires zero external `protoc` binary and converts the linked Wire schema
 * directly into `FileDescriptorProto`s for `ProtobufSchemaConverter` & `DescriptorRegistry`.
 */
class WireProtoSchemaAdapter(
  registry: DescriptorRegistry = DescriptorRegistry.shared
) extends ProtoSourceParserPort {

  private val importRegex = """(?m)^\s*import\s+(?:public\s+|weak\s+)?"([^"]+)"\s*;""".r
  private val editionRegex = """(?m)^\s*edition\s*=\s*"([^"]+)"\s*;""".r

  // Extract bundled google/protobuf/*.proto resources from protobuf-java so Wire can resolve
  // well-known types it doesn't ship internally (such as google/protobuf/field_mask.proto).
  private lazy val wellKnownProtosRoot: Option[Path] = {
    try {
      val root = Files.createTempDirectory("protoform-wkt-")
      root.toFile.deleteOnExit()
      val cl = getClass.getClassLoader
      var extractedAny = false
      ProtobufSchemaConverter.wellKnownDescriptors.keys.foreach { resPath =>
        Option(cl.getResourceAsStream(resPath)).foreach { in =>
          try {
            val target = root.resolve(resPath)
            Files.createDirectories(target.getParent)
            Files.copy(in, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            target.toFile.deleteOnExit()
            extractedAny = true
          } finally {
            in.close()
          }
        }
      }
      if (extractedAny) Some(root) else None
    } catch {
      case NonFatal(_) => None
    }
  }

  override def loadProtoFiles(
    protoFiles: List[Path],
    includeDirs: List[Path],
    protocExecutable: Option[String] = None
  ): Either[DomainError, List[ServiceSchema]] = {
    val cleanFiles = protoFiles.map(_.toAbsolutePath.normalize()).distinct
    if (cleanFiles.isEmpty) {
      return Left(DomainError.SchemaParseError("wire-parser", "No .proto files were selected."))
    }

    val missingFile = cleanFiles.find(p => !Files.exists(p) || !Files.isRegularFile(p))
    if (missingFile.isDefined) {
      return Left(DomainError.SchemaParseError(missingFile.get.toString, "Selected .proto file does not exist."))
    }

    val missingInclude = includeDirs.find(d => !Files.exists(d) || !Files.isDirectory(d))
    if (missingInclude.isDefined) {
      return Left(DomainError.SchemaParseError(missingInclude.get.toString, "Include directory does not exist."))
    }

    val editionFile = cleanFiles.flatMap { f =>
      val content = try Files.readString(f, StandardCharsets.UTF_8) catch { case NonFatal(_) => "" }
      editionRegex.findFirstMatchIn(content).map(m => (f, m.group(1)))
    }.headOption
    if (editionFile.isDefined) {
      val (file, ed) = editionFile.get
      return Left(DomainError.SchemaParseError(
        file.toString,
        s"File uses Protobuf edition '$ed'. Configure 'protoc' (v27+) in Settings to compile Protobuf Editions .proto files (or load a compiled .desc file / use Server Reflection)."
      ))
    }

    try {
      val explicitRoots = includeDirs.map(_.toAbsolutePath.normalize()).distinct
      val inferredRoots = inferImportRoots(cleanFiles, explicitRoots)
      val parentRoots = cleanFiles.flatMap(p => Option(p.getParent)).distinct
      // Exclude child directories already nested under an explicit or inferred root so Wire
      // never sees overlapping nested protoPaths (which can break relative imports).
      val topExplicitAndInferred = (explicitRoots ++ inferredRoots).distinct
      val nonOverlappingInferred = inferredRoots.filterNot(r => explicitRoots.exists(e => r != e && r.startsWith(e)))
      val nonOverlappingParents = parentRoots.filterNot(p => topExplicitAndInferred.exists(r => p.startsWith(r)))
      val allRoots = (explicitRoots ++ nonOverlappingInferred ++ nonOverlappingParents).distinct

      val sourceLocations = cleanFiles.map { file =>
        val root = selectBestRoot(file, explicitRoots, nonOverlappingInferred, allRoots)
        val relPath = root.relativize(file).toString.replace('\\', '/')
        WireLocation.get(root.toString, relPath)
      }.distinct

      val protoPathLocations = (allRoots ++ wellKnownProtosRoot.toList).distinct.map(r => WireLocation.get(r.toString))

      val loader = new SchemaLoader(FileSystems.getDefault)
      loader.setLoadExhaustively(false)
      loader.initRoots(sourceLocations.asJava, protoPathLocations.asJava)
      val schema = loader.loadSchema()

      val protosByName = schema.getProtoFiles.asScala.flatMap { pf =>
        val normalizedName = pf.getLocation.getPath.replace('\\', '/')
        if (ProtobufSchemaConverter.wellKnownDescriptors.contains(normalizedName)) {
          None
        } else {
          Some(normalizedName -> convertProtoFile(pf, schema, normalizedName))
        }
      }.toMap

      val built = ProtobufSchemaConverter.buildFileDescriptors(protosByName)
      val services = ProtobufSchemaConverter.assembleServiceSchemas(serviceNamesFilter = None, built, registry)
      if (services.isEmpty) {
        Left(DomainError.SchemaParseError(cleanFiles.head.toString, "Selected .proto files contained no gRPC services."))
      } else {
        Right(services)
      }
    } catch {
      case NonFatal(e) =>
        Left(DomainError.SchemaParseError(
          cleanFiles.head.toString,
          Option(e.getMessage).filter(_.nonEmpty).getOrElse(e.getClass.getSimpleName)
        ))
    }
  }

  /**
   * Scans `import "foo/bar.proto";` statements in selected files and walks up ancestor
   * directories so package-relative imports resolve even if the user didn't pass `-I`.
   */
  private def inferImportRoots(protoFiles: List[Path], explicitRoots: List[Path]): List[Path] = {
    val discovered = ListBuffer.empty[Path]
    protoFiles.foreach { file =>
      val content =
        try Files.readString(file, StandardCharsets.UTF_8)
        catch { case NonFatal(_) => "" }
      val imports = importRegex.findAllMatchIn(content).map(_.group(1)).toList
        .filterNot(imp => ProtobufSchemaConverter.wellKnownDescriptors.contains(imp))

      if (imports.nonEmpty) {
        val ancestors = Option(file.getParent).toList.flatMap { parent =>
          Iterator.iterate(parent)(_.getParent).takeWhile(_ != null).take(6).toList
        }
        imports.foreach { imp =>
          ancestors.find { dir =>
            try Files.exists(dir.resolve(imp))
            catch { case NonFatal(_) => false }
          }.foreach { matchedRoot =>
            if (!explicitRoots.contains(matchedRoot) && !discovered.contains(matchedRoot)) {
              discovered += matchedRoot
            }
          }
        }
      }
    }
    discovered.toList
  }

  private def selectBestRoot(
    file: Path,
    explicitRoots: List[Path],
    inferredRoots: List[Path],
    allRoots: List[Path]
  ): Path = {
    explicitRoots.find(r => file.startsWith(r))
      .orElse(inferredRoots.find(r => file.startsWith(r)))
      .orElse(allRoots.find(r => file.startsWith(r)))
      .getOrElse(file.getParent)
  }

  private def convertProtoFile(
    pf: WireProtoFile,
    schema: WireSchema,
    normalizedName: String
  ): DescriptorProtos.FileDescriptorProto = {
    val builder = DescriptorProtos.FileDescriptorProto.newBuilder()
      .setName(normalizedName)

    Option(pf.getPackageName).filter(_.nonEmpty).foreach(builder.setPackage)

    val syntaxStr = Option(pf.getSyntax).map(_.toString.toLowerCase) match {
      case Some(s) if s.contains("2") => "proto2"
      case _                          => "proto3"
    }
    builder.setSyntax(syntaxStr)

    val isProto3 = syntaxStr == "proto3"

    val publicImports = pf.getPublicImports.asScala.toList
    val regularImports = pf.getImports.asScala.toList
    val weakImports = pf.getWeakImports.asScala.toList
    val allDeps = (regularImports ++ publicImports ++ weakImports).distinct
    allDeps.zipWithIndex.foreach { case (dep, idx) =>
      builder.addDependency(dep)
      if (publicImports.contains(dep)) {
        builder.addPublicDependency(idx)
      }
    }

    pf.getTypes.asScala.foreach {
      case msg: WireMessageType =>
        builder.addMessageType(convertMessage(msg, schema, isProto3))
      case en: WireEnumType =>
        builder.addEnumType(convertEnum(en))
      case _ => ()
    }

    pf.getServices.asScala.foreach { svc =>
      builder.addService(convertService(svc))
    }

    builder.build()
  }

  private def convertMessage(
    msg: WireMessageType,
    schema: WireSchema,
    isProto3: Boolean
  ): DescriptorProtos.DescriptorProto = {
    val builder = DescriptorProtos.DescriptorProto.newBuilder()
      .setName(msg.getName)

    msg.getNestedTypes.asScala.foreach {
      case nestedMsg: WireMessageType =>
        builder.addNestedType(convertMessage(nestedMsg, schema, isProto3))
      case nestedEnum: WireEnumType =>
        builder.addEnumType(convertEnum(nestedEnum))
      case _ => ()
    }

    // Track oneof indices: real oneofs first, then synthetic proto3 optional oneofs.
    var nextOneofIdx = 0
    val wireOneOfs = msg.getOneOfs.asScala.toList
    wireOneOfs.foreach { oneOf =>
      val oi = nextOneofIdx
      nextOneofIdx += 1
      builder.addOneofDecl(DescriptorProtos.OneofDescriptorProto.newBuilder().setName(oneOf.getName))
      oneOf.getFields.asScala.foreach { field =>
        val fb = convertStandardField(field, schema, isProto3, explicitOneofIndex = Some(oi))
        builder.addField(fb)
      }
    }

    val enclosingFullName = msg.getType.toString
    msg.getDeclaredFields.asScala.foreach { field =>
      val wt = field.getType
      if (wt != null && wt.isMap) {
        val entryName = toMapEntryName(field.getName)
        val entryMsg = buildMapEntryMessage(entryName, wt.getKeyType, wt.getValueType, schema)
        builder.addNestedType(entryMsg)
        val fb = DescriptorProtos.FieldDescriptorProto.newBuilder()
          .setName(field.getName)
          .setNumber(field.getTag)
          .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_REPEATED)
          .setType(DescriptorProtos.FieldDescriptorProto.Type.TYPE_MESSAGE)
          .setTypeName(s".$enclosingFullName.$entryName")
        Option(field.getJsonName).filter(_.nonEmpty).foreach(fb.setJsonName)
        builder.addField(fb)
      } else {
        val isProto3Optional = isProto3 && field.getLabel == WireField.Label.OPTIONAL
        if (isProto3Optional) {
          val synthIdx = nextOneofIdx
          nextOneofIdx += 1
          builder.addOneofDecl(DescriptorProtos.OneofDescriptorProto.newBuilder().setName(s"_${field.getName}"))
          val fb = convertStandardField(field, schema, isProto3, explicitOneofIndex = Some(synthIdx))
          fb.setProto3Optional(true)
          builder.addField(fb)
        } else {
          val fb = convertStandardField(field, schema, isProto3, explicitOneofIndex = None)
          builder.addField(fb)
        }
      }
    }

    builder.build()
  }

  private def convertStandardField(
    field: WireField,
    schema: WireSchema,
    isProto3: Boolean,
    explicitOneofIndex: Option[Int]
  ): DescriptorProtos.FieldDescriptorProto.Builder = {
    val fb = DescriptorProtos.FieldDescriptorProto.newBuilder()
      .setName(field.getName)
      .setNumber(field.getTag)

    val label =
      if (field.isRepeated) DescriptorProtos.FieldDescriptorProto.Label.LABEL_REPEATED
      else if (field.isRequired && !isProto3) DescriptorProtos.FieldDescriptorProto.Label.LABEL_REQUIRED
      else DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL
    fb.setLabel(label)

    Option(field.getJsonName).filter(_.nonEmpty).foreach(fb.setJsonName)
    Option(field.getDefault).filter(_.nonEmpty).foreach(fb.setDefaultValue)
    explicitOneofIndex.foreach(fb.setOneofIndex)

    applyFieldType(fb, field.getType, schema)
    fb
  }

  private def buildMapEntryMessage(
    entryName: String,
    keyType: WireProtoType,
    valueType: WireProtoType,
    schema: WireSchema
  ): DescriptorProtos.DescriptorProto = {
    val keyField = DescriptorProtos.FieldDescriptorProto.newBuilder()
      .setName("key")
      .setNumber(1)
      .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)
    applyFieldType(keyField, keyType, schema)

    val valueField = DescriptorProtos.FieldDescriptorProto.newBuilder()
      .setName("value")
      .setNumber(2)
      .setLabel(DescriptorProtos.FieldDescriptorProto.Label.LABEL_OPTIONAL)
    applyFieldType(valueField, valueType, schema)

    DescriptorProtos.DescriptorProto.newBuilder()
      .setName(entryName)
      .addField(keyField)
      .addField(valueField)
      .setOptions(DescriptorProtos.MessageOptions.newBuilder().setMapEntry(true))
      .build()
  }

  private def applyFieldType(
    fb: DescriptorProtos.FieldDescriptorProto.Builder,
    wt: WireProtoType,
    schema: WireSchema
  ): Unit = {
    scalarType(wt) match {
      case Some(t) =>
        fb.setType(t)
      case None =>
        val resolvedType = Option(schema.getType(wt))
        val isEnum = resolvedType.exists(_.isInstanceOf[WireEnumType])
        fb.setType(
          if (isEnum) DescriptorProtos.FieldDescriptorProto.Type.TYPE_ENUM
          else DescriptorProtos.FieldDescriptorProto.Type.TYPE_MESSAGE
        )
        fb.setTypeName("." + wt.toString)
    }
  }

  private def scalarType(wt: WireProtoType): Option[DescriptorProtos.FieldDescriptorProto.Type] = {
    if (wt == WireProtoType.DOUBLE) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_DOUBLE)
    else if (wt == WireProtoType.FLOAT) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_FLOAT)
    else if (wt == WireProtoType.INT64) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_INT64)
    else if (wt == WireProtoType.UINT64) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_UINT64)
    else if (wt == WireProtoType.INT32) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_INT32)
    else if (wt == WireProtoType.FIXED64) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_FIXED64)
    else if (wt == WireProtoType.FIXED32) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_FIXED32)
    else if (wt == WireProtoType.BOOL) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_BOOL)
    else if (wt == WireProtoType.STRING) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_STRING)
    else if (wt == WireProtoType.BYTES) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_BYTES)
    else if (wt == WireProtoType.UINT32) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_UINT32)
    else if (wt == WireProtoType.SFIXED32) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_SFIXED32)
    else if (wt == WireProtoType.SFIXED64) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_SFIXED64)
    else if (wt == WireProtoType.SINT32) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_SINT32)
    else if (wt == WireProtoType.SINT64) Some(DescriptorProtos.FieldDescriptorProto.Type.TYPE_SINT64)
    else None
  }

  private def convertEnum(en: WireEnumType): DescriptorProtos.EnumDescriptorProto = {
    val builder = DescriptorProtos.EnumDescriptorProto.newBuilder()
      .setName(en.getName)
    en.getConstants.asScala.foreach { c =>
      builder.addValue(
        DescriptorProtos.EnumValueDescriptorProto.newBuilder()
          .setName(c.getName)
          .setNumber(c.getTag)
      )
    }
    builder.build()
  }

  private def convertService(svc: WireService): DescriptorProtos.ServiceDescriptorProto = {
    val builder = DescriptorProtos.ServiceDescriptorProto.newBuilder()
      .setName(svc.name())
    svc.rpcs().asScala.foreach { rpc =>
      builder.addMethod(
        DescriptorProtos.MethodDescriptorProto.newBuilder()
          .setName(rpc.getName)
          .setInputType("." + rpc.getRequestType.toString)
          .setOutputType("." + rpc.getResponseType.toString)
          .setClientStreaming(rpc.getRequestStreaming)
          .setServerStreaming(rpc.getResponseStreaming)
      )
    }
    builder.build()
  }

  private def toMapEntryName(fieldName: String): String = {
    val camel = fieldName.split("_").filter(_.nonEmpty).map { part =>
      s"${part.head.toUpper}${part.tail}"
    }.mkString
    s"${camel}Entry"
  }
}
