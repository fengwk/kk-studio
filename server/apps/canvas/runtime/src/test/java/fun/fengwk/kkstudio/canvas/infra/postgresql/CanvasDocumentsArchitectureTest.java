package fun.fengwk.kkstudio.canvas.infra.postgresql;

import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

import fun.fengwk.kkstudio.canvas.CanvasDocument;

class CanvasDocumentsArchitectureTest {

  @Test
  void transactionalDocumentServiceStaysOutsideDomainPackage() {
    // 旧实现与领域文档同包，把 Spring 事务和 PostgreSQL 编排带入了领域包。
    assertNotEquals(CanvasDocument.class.getPackageName(), CanvasDocuments.class.getPackageName());
  }
}
