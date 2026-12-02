-- Existing prescription items remain PENDING; historical delivery requests
-- remain readable but never gain item approval by inference.
CREATE TYPE "ItemVerificationStatus" AS ENUM ('PENDING', 'APPROVED', 'REJECTED');

ALTER TABLE "t_prescription_item"
  ADD COLUMN "verification_status" "ItemVerificationStatus" NOT NULL DEFAULT 'PENDING',
  ADD COLUMN "decided_by_id" TEXT,
  ADD COLUMN "decided_at" TIMESTAMP(3),
  ADD COLUMN "rejection_reason" TEXT;

ALTER TABLE "t_delivery_request" ADD COLUMN "prescription_item_id" TEXT;

CREATE UNIQUE INDEX "t_delivery_request_prescription_item_id_key"
  ON "t_delivery_request"("prescription_item_id");
CREATE INDEX "t_prescription_item_verification_status_idx"
  ON "t_prescription_item"("verification_status");

ALTER TABLE "t_prescription_item"
  ADD CONSTRAINT "t_prescription_item_decided_by_id_fkey"
  FOREIGN KEY ("decided_by_id") REFERENCES "m_user"("id") ON DELETE SET NULL ON UPDATE CASCADE;
ALTER TABLE "t_delivery_request"
  ADD CONSTRAINT "t_delivery_request_prescription_item_id_fkey"
  FOREIGN KEY ("prescription_item_id") REFERENCES "t_prescription_item"("id") ON DELETE SET NULL ON UPDATE CASCADE;
