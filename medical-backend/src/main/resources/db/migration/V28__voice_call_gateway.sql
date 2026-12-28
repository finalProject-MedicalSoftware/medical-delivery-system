-- Panggilan suara ke tablet yang dipasangkan lewat gateway (kode 6 digit) tidak punya baris di m_hmi_device.
-- device_id kosong = panggilan lewat gateway. Aditif, data lama tidak berubah.
ALTER TABLE h_voice_call ALTER COLUMN device_id DROP NOT NULL;
