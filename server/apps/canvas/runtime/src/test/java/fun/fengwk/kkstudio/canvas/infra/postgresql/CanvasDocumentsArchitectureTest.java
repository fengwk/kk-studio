package fun.fengwk.kkstudio.canvas.infra.postgresql;

import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.canvas.CanvasDocument;

class CanvasDocumentsArchitectureTest {

  @Test
  void transactionalDocumentServiceStaysOutsideDomainPackage() {
    // 领域文档类型与 Spring 事务、PostgreSQL 编排分属不同包。
    assertNotEquals(CanvasDocument.class.getPackageName(), CanvasDocuments.class.getPackageName());
  }
}
