/*
 * Copyright 2023 The Project Authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.spdx.sbom.gradle.utils;

import com.google.common.collect.ImmutableList;
import com.google.common.hash.Hashing;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import org.gradle.api.artifacts.ModuleVersionIdentifier;
import org.gradle.api.artifacts.component.ComponentArtifactIdentifier;
import org.gradle.api.artifacts.component.ComponentIdentifier;
import org.gradle.api.artifacts.component.ModuleComponentIdentifier;
import org.gradle.api.artifacts.component.ProjectComponentIdentifier;
import org.gradle.api.artifacts.result.ResolvedComponentResult;
import org.gradle.api.artifacts.result.ResolvedDependencyResult;
import org.gradle.api.internal.artifacts.result.DefaultResolvedComponentResult;
import org.gradle.api.internal.artifacts.result.ResolvedComponentResultInternal;
import org.gradle.api.logging.Logger;
import org.gradle.util.GradleVersion;
import org.jetbrains.annotations.NotNull;
import org.spdx.core.InvalidSPDXAnalysisException;
import org.spdx.library.ModelCopyManager;
import org.spdx.library.model.v2.ReferenceType;
import org.spdx.library.model.v2.SpdxConstantsCompatV2;
import org.spdx.library.model.v2.SpdxDocument;
import org.spdx.library.model.v2.SpdxItem;
import org.spdx.library.model.v2.SpdxModelFactoryCompatV2;
import org.spdx.library.model.v2.SpdxPackage;
import org.spdx.library.model.v2.SpdxPackage.SpdxPackageBuilder;
import org.spdx.library.model.v2.enumerations.ChecksumAlgorithm;
import org.spdx.library.model.v2.enumerations.ReferenceCategory;
import org.spdx.library.model.v2.enumerations.RelationshipType;
import org.spdx.library.model.v2.license.AnyLicenseInfo;
import org.spdx.library.model.v2.license.SpdxNoAssertionLicense;
import org.spdx.sbom.gradle.extensions.SpdxSbomTaskExtension;
import org.spdx.sbom.gradle.maven.MavenPackageSupplierBuilder;
import org.spdx.sbom.gradle.maven.PomInfo;
import org.spdx.sbom.gradle.project.DocumentInfo;
import org.spdx.sbom.gradle.project.ProjectInfo;
import org.spdx.sbom.gradle.project.ScmInfo;
import org.spdx.sbom.gradle.uri.URIs;
import org.spdx.storage.IModelStore;
import org.spdx.storage.IModelStore.IdType;

public class SpdxDocumentBuilder {
  private final SpdxDocument doc;
  private final SpdxPackage rootPackage;
  private final RootPackageIdentifier rootPackageId;
  private final SpdxLicenses licenses;
  private final ProjectInfo thisProject;
  private final Map<String, ProjectInfo> allProjectInfo;
  private final HashMap<ComponentIdentifier, SpdxPackage> spdxPackages = new HashMap<>();

  private final HashMap<ComponentIdentifier, LinkedHashSet<ComponentIdentifier>> tree =
      new LinkedHashMap<>();
  private final Map<ComponentIdentifier, Set<File>> resolvedExternalArtifacts;
  private final Map<String, URI> mavenArtifactRepositories;
  private final Map<String, PomInfo> poms;
  private final Logger logger;
  private final DocumentInfo documentInfo;
  private final AnyLicenseInfo thisProjectLicense;

  @Nullable private final SpdxSbomTaskExtension taskExtension;
  private final ScmInfo scmInfo;

  private final boolean ignoreNonMavenDependencies;

  private static class RootPackageIdentifier implements ComponentIdentifier {
    @Override
    public @NotNull String getDisplayName() {
      return "rootProject";
    }
  }

  public SpdxDocumentBuilder(
      ProjectInfo thisProject,
      Map<String, ProjectInfo> allProjectInfo,
      Logger logger,
      IModelStore modelStore,
      Map<ComponentArtifactIdentifier, File> resolvedExternalArtifacts,
      Map<String, URI> mavenArtifactRepositories,
      Map<String, PomInfo> poms,
      @Nullable SpdxSbomTaskExtension spdxSbomTaskExtension,
      DocumentInfo documentInfo,
      ScmInfo scmInfo,
      @Nullable String declaredLicense,
      SpdxKnownLicenses knownLicenses,
      boolean ignoreNonMavenDependencies)
      throws InvalidSPDXAnalysisException {
    this.documentInfo = documentInfo;
    doc =
        SpdxModelFactoryCompatV2.createSpdxDocumentV2(
            modelStore, documentInfo.getNamespace(), new ModelCopyManager());
    doc.setName(documentInfo.getName());

    ImmutableList.Builder<String> creators = ImmutableList.builder();
    creators.add("Tool: spdx-gradle-plugin");
    documentInfo.getCreator().ifPresent(creators::add);

    doc.setCreationInfo(
        doc.createCreationInfo(
            creators.build(),
            ZonedDateTime.now(ZoneOffset.UTC)
                .truncatedTo(ChronoUnit.SECONDS)
                .format(DateTimeFormatter.ISO_DATE_TIME)));
    this.licenses = SpdxLicenses.newSpdxLicenes(logger, doc, knownLicenses);
    this.logger = logger;
    this.thisProject = thisProject;
    this.thisProjectLicense =
        declaredLicense != null
            ? licenses.parseSpdxLicense(declaredLicense)
            : licenses.asSpdxLicense(thisProject.getLicenses());

    if (documentInfo.getUberPackageInfo().isPresent()) {
      var uberPackageInfo = documentInfo.getUberPackageInfo().get();
      this.rootPackage =
          doc.createPackage(
                  doc.getModelStore().getNextId(IdType.SpdxId),
                  uberPackageInfo.getName(),
                  new SpdxNoAssertionLicense(),
                  "NOASSERTION",
                  thisProjectLicense)
              .setSupplier(uberPackageInfo.getSupplier())
              .setVersionInfo(uberPackageInfo.getVersion())
              .setDownloadLocation("NOASSERTION")
              .setFilesAnalyzed(false)
              .build();
      this.rootPackageId = new RootPackageIdentifier();
      doc.setDocumentDescribes(Collections.singletonList(this.rootPackage));
      this.spdxPackages.put(rootPackageId, rootPackage);
      this.tree.putIfAbsent(rootPackageId, new LinkedHashSet<>());
    } else {
      this.rootPackage = null;
      this.rootPackageId = null;
    }

    this.scmInfo = scmInfo;
    this.allProjectInfo = allProjectInfo;

    this.resolvedExternalArtifacts =
        resolvedExternalArtifacts.entrySet().stream()
            .filter(
                e -> !(e.getKey().getComponentIdentifier() instanceof ProjectComponentIdentifier))
            .collect(
                Collectors.groupingBy(
                    e -> e.getKey().getComponentIdentifier(),
                    Collectors.mapping(
                        Entry::getValue, Collectors.toCollection(LinkedHashSet::new))));
    this.mavenArtifactRepositories = mavenArtifactRepositories;
    this.poms = poms;

    this.ignoreNonMavenDependencies = ignoreNonMavenDependencies;

    this.taskExtension = spdxSbomTaskExtension;
  }

  public void add(ResolvedComponentResult root) throws InvalidSPDXAnalysisException, IOException {
    add(rootPackageId, root, new HashSet<>());
    List<SpdxItem> rootPackages =
        rootPackage != null
            ? List.of(rootPackage)
            : spdxPackages.containsKey(root.getId())
                ? List.of(spdxPackages.get(root.getId()))
                : List.of();
    doc.setDocumentDescribes(rootPackages);

    for (var pkg : tree.keySet()) {
      for (var child : tree.get(pkg)) {
        var rel =
            doc.createRelationship(spdxPackages.get(child), RelationshipType.DEPENDS_ON, null);
        spdxPackages.get(pkg).addRelationship(rel);
      }
    }
  }

  private void add(
      ComponentIdentifier parent,
      ResolvedComponentResult component,
      Set<ComponentIdentifier> visited)
      throws InvalidSPDXAnalysisException, IOException {
    if (visited.contains(component.getId())) {
      return;
    }
    visited.add(component.getId());

    ComponentIdentifier effectiveParent;
    if (maybeAddPackage(parent, component)) {
      effectiveParent = component.getId();
    } else {
      effectiveParent = parent;
    }

    for (var child : component.getDependencies()) {
      if (child instanceof ResolvedDependencyResult) {
        add(effectiveParent, ((ResolvedDependencyResult) child).getSelected(), visited);
      }
    }
  }

  private boolean maybeAddPackage(ComponentIdentifier parent, ResolvedComponentResult component)
      throws InvalidSPDXAnalysisException, IOException {
    if (spdxPackages.containsKey(component.getId())) {
      return true;
    }

    Optional<SpdxPackage> maybePackage = createPackageIfNeeded(component);
    if (maybePackage.isEmpty()) {
      logger.info("ignoring: " + component.getId());
      return false;
    }

    spdxPackages.put(component.getId(), maybePackage.get());
    tree.putIfAbsent(component.getId(), new LinkedHashSet<>());
    if (parent != null) {
      tree.get(parent).add(component.getId());
    }

    return true;
  }

  private Optional<SpdxPackage> createPackageIfNeeded(ResolvedComponentResult component)
      throws InvalidSPDXAnalysisException, IOException {
    if (component.getId() instanceof ProjectComponentIdentifier) {
      return shouldCreatePackageForProject(component)
          ? Optional.of(createProjectPackage(component))
          : Optional.empty();
    } else if (component.getId() instanceof ModuleComponentIdentifier) {
      return createMavenModulePackage(component);
    } else {
      throw new RuntimeException(
          "Unknown package type: "
              + component.getClass().getName()
              + " "
              + component.getId().getClass().getName()
              + " "
              + component.getId());
    }
  }

  private boolean shouldCreatePackageForProject(ResolvedComponentResult resolvedComponentResult) {
    if (taskExtension == null) {
      return true;
    }
    var projectId = (ProjectComponentIdentifier) resolvedComponentResult.getId();
    ProjectInfo pi = allProjectInfo.get(projectId.getProjectPath());
    return taskExtension.shouldCreatePackageForProject(pi);
  }

  private SpdxPackage createProjectPackage(ResolvedComponentResult resolvedComponentResult)
      throws InvalidSPDXAnalysisException {
    var projectId = (ProjectComponentIdentifier) resolvedComponentResult.getId();

    var pi = getResolvedProjectInfo(projectId.getProjectPath());
    var version = pi.getVersion();

    if (ProjectInfo.VERSION_UNKNOWN.equals(version)) {
      logger.warn(
          "spdx sboms require a version but project: "
              + pi.getName()
              + " has no known version due to project isolation, use org.spdx.sbom.settings settings plugin to fix");
      version = "NOASSERTION";
    } else if (ProjectInfo.VERSION_UNSPECIFIED.equals(version)) {
      logger.warn(
          "spdx sboms require a version but project: "
              + pi.getName()
              + " has no specified version");
      version = "NOASSERTION";
    }
    var supplier = documentInfo.getSupplier().orElse("NOASSERTION");
    if (supplier.equals("NOASSERTION")) {
      logger.warn("supplier not set for project " + pi.getName());
    }
    SpdxPackageBuilder builder =
        doc.createPackage(
                doc.getModelStore().getNextId(IdType.SpdxId),
                pi.getName(),
                new SpdxNoAssertionLicense(),
                "NOASSERTION",
                declaredLicense(pi))
            .setFilesAnalyzed(false)
            .setDescription(pi.getDescription().orElse(""))
            .setDownloadLocation("NOASSERTION")
            .setVersionInfo(version)
            .setSupplier(supplier);

    // we want to eventually use downloadLocation instead of sourceInfo, but we'll use sourceInfo
    // for now since we don't have good defaults
    if (taskExtension != null) {
      builder.setSourceInfo(taskExtension.mapScmForProject(scmInfo, pi).getDownloadLocation(pi));
    } else {
      builder.setSourceInfo(scmInfo.getDownloadLocation(pi));
    }

    if (pi.getMavenCoordinates().isPresent()) {
      var coordinates = pi.getMavenCoordinates().get();
      var externalRef =
          doc.createExternalRef(
              ReferenceCategory.PACKAGE_MANAGER,
              new ReferenceType(SpdxConstantsCompatV2.SPDX_LISTED_REFERENCE_TYPES_PREFIX + "purl"),
              URIs.toPurl(
                  coordinates.getGroup(), coordinates.getArtifact(), coordinates.getVersion()),
              null);
      builder.setExternalRefs(List.of(externalRef));
    }
    return builder.build();
  }

  private Optional<SpdxPackage> createMavenModulePackage(
      ResolvedComponentResult resolvedComponentResult)
      throws InvalidSPDXAnalysisException, IOException {

    // if the project doesn't resolve to anything, ignore it
    Set<File> dependencyFiles = resolvedExternalArtifacts.get(resolvedComponentResult.getId());
    if (dependencyFiles != null && !dependencyFiles.isEmpty()) {
      ModuleVersionIdentifier moduleId = resolvedComponentResult.getModuleVersion();
      PomInfo pomInfo = poms.get(resolvedComponentResult.getId().getDisplayName());
      if (pomInfo == null) {
        if (ignoreNonMavenDependencies) {
          logger.warn("Ignoring dependency without POM file: " + moduleId);
          return Optional.empty();
        } else {
          throw new RuntimeException("No POM file found for dependency " + moduleId);
        }
      }

      AnyLicenseInfo license;
      try {
        license = licenses.asSpdxLicense(pomInfo.getLicenses());
      } catch (InvalidSPDXAnalysisException e) {
        throw new InvalidSPDXAnalysisException("Component: " + resolvedComponentResult, e);
      }

      String sourceRepo;
      if (GradleVersion.current().compareTo(GradleVersion.version("8.2")) < 0) {
        sourceRepo =
            ((ResolvedComponentResultInternal) resolvedComponentResult).getRepositoryName();
      } else {
        sourceRepo = ((DefaultResolvedComponentResult) resolvedComponentResult).getRepositoryId();
      }
      if (sourceRepo == null) {
        throw new RuntimeException("Source repo was null?");
      }

      // Gradle 8.2 has an issue that causes sourceRepo to be a generated id instead of the name
      // Gradle 8.2.1 resolved that issue
      var repoUri = mavenArtifactRepositories.get(sourceRepo);

      var currentRepoUri = repoUri;
      if (taskExtension != null) {
        currentRepoUri = taskExtension.mapRepoUri(currentRepoUri, moduleId);
      }

      if (dependencyFiles.size() == 1) {
        return Optional.of(
            createFlatMavenPackage(
                moduleId, dependencyFiles.iterator().next(), currentRepoUri, license, pomInfo));
      } else {
        return Optional.of(
            createContainerMavenPackage(
                moduleId, dependencyFiles, currentRepoUri, license, pomInfo));
      }
    }
    return Optional.empty();
  }

  private SpdxPackage createFlatMavenPackage(
      ModuleVersionIdentifier moduleId,
      File dependencyFile,
      @Nullable URI repoUri,
      AnyLicenseInfo license,
      PomInfo pomInfo)
      throws InvalidSPDXAnalysisException, IOException {
    String classifier = getClassifier(moduleId, dependencyFile.getName()).orElse(null);
    String extension = getExtension(dependencyFile.getName());
    SpdxPackageBuilder spdxPkgBuilder =
        doc.createPackage(
                doc.getModelStore().getNextId(IdType.SpdxId),
                moduleId.getGroup()
                    + ":"
                    + moduleId.getName()
                    + (classifier != null ? ":" + classifier : ""),
                new SpdxNoAssertionLicense(),
                "NOASSERTION",
                license)
            .setSupplier(MavenPackageSupplierBuilder.buildPackageSupplier(pomInfo))
            .setVersionInfo(moduleId.getVersion())
            .setFilesAnalyzed(false);

    if (repoUri != null) {
      spdxPkgBuilder.setDownloadLocation(
          URIs.toDownloadLocation(repoUri, moduleId, dependencyFile.getName()).toString());
      var externalRef =
          doc.createExternalRef(
              ReferenceCategory.PACKAGE_MANAGER,
              new ReferenceType(SpdxConstantsCompatV2.SPDX_LISTED_REFERENCE_TYPES_PREFIX + "purl"),
              URIs.toPurl(repoUri, moduleId, classifier, extension),
              null);
      spdxPkgBuilder.setExternalRefs(List.of(externalRef));
    } else {
      spdxPkgBuilder.setDownloadLocation("NOASSERTION");
    }

    String sha1 =
        com.google.common.io.Files.asByteSource(dependencyFile).hash(Hashing.sha1()).toString();
    var checksumSha1 = doc.createChecksum(ChecksumAlgorithm.SHA1, sha1);
    String sha256 =
        com.google.common.io.Files.asByteSource(dependencyFile).hash(Hashing.sha256()).toString();
    var checksumSha256 = doc.createChecksum(ChecksumAlgorithm.SHA256, sha256);
    spdxPkgBuilder.setChecksums(List.of(checksumSha1, checksumSha256));

    return spdxPkgBuilder.build();
  }

  private SpdxPackage createContainerMavenPackage(
      ModuleVersionIdentifier moduleId,
      Set<File> dependencyFiles,
      @Nullable URI repoUri,
      AnyLicenseInfo license,
      PomInfo pomInfo)
      throws InvalidSPDXAnalysisException, IOException {
    SpdxPackageBuilder componentPkgBuilder =
        doc.createPackage(
                doc.getModelStore().getNextId(IdType.SpdxId),
                moduleId.getGroup() + ":" + moduleId.getName(),
                new SpdxNoAssertionLicense(),
                "NOASSERTION",
                license)
            .setSupplier(MavenPackageSupplierBuilder.buildPackageSupplier(pomInfo))
            .setVersionInfo(moduleId.getVersion())
            .setDownloadLocation("NOASSERTION")
            .setFilesAnalyzed(false);

    SpdxPackage componentPackage = componentPkgBuilder.build();

    List<File> sortedFiles = new ArrayList<>(dependencyFiles);
    sortedFiles.sort((f1, f2) -> f1.getName().compareTo(f2.getName()));
    for (File dependencyFile : sortedFiles) {
      SpdxPackage filePackage =
          createFlatMavenPackage(moduleId, dependencyFile, repoUri, license, pomInfo);
      var containsRel = doc.createRelationship(filePackage, RelationshipType.CONTAINS, null);
      componentPackage.addRelationship(containsRel);
    }

    return componentPackage;
  }

  /**
   * Merge information determined by the system with user provided project info (missing due to
   * project isolation), the project for which we are generating the sbom for will not be overridden
   * as it already provides all information to the task.
   */
  ProjectInfo getResolvedProjectInfo(String projectPath) {
    if (projectPath.equals(thisProject.getPath())) {
      return thisProject;
    }

    return allProjectInfo.get(projectPath);
  }

  // Note: This prefix matching keys off "name-version-", which does not match timestamped filenames
  // of resolved SNAPSHOT versions (e.g. name-version-timestamp-build.jar). Classifiers on snapshots
  // may be silently dropped.
  private static Optional<String> getClassifier(ModuleVersionIdentifier moduleId, String filename) {
    String prefix = moduleId.getName() + "-" + moduleId.getVersion() + "-";
    if (filename.startsWith(prefix)) {
      int extIndex = filename.lastIndexOf('.');
      if (extIndex > prefix.length()) {
        return Optional.of(filename.substring(prefix.length(), extIndex));
      }
    }
    return Optional.empty();
  }

  private static String getExtension(String filename) {
    int extIndex = filename.lastIndexOf('.');
    if (extIndex > 0 && extIndex < filename.length() - 1) {
      return filename.substring(extIndex + 1);
    }
    return "";
  }

  private AnyLicenseInfo declaredLicense(ProjectInfo projectInfo)
      throws InvalidSPDXAnalysisException {
    return projectInfo.getPath().equals(thisProject.getPath())
        ? thisProjectLicense
        : licenses.asSpdxLicense(projectInfo.getLicenses());
  }

  public SpdxDocument getSpdxDocument() {
    return doc;
  }
}
