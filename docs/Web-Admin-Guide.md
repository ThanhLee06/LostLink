# Hướng dẫn chạy Web Admin LostLink (ADM-2)

## 1. Tạo hoặc cấp quyền tài khoản Admin demo
```powershell
cd repo\backend
.\.venv\Scripts\python.exe scripts\set_admin_claim.py --email admin@ut.edu.vn --password AdminPass123! --create
```
*(Nếu tài khoản đã tồn tại sẵn thì bỏ `--create --password ...`)*.

## 2. Khởi động Backend & truy cập Web Admin
```powershell
cd repo\backend
.\.venv\Scripts\python.exe -m uvicorn app.main:app --host 0.0.0.0 --port 8000
```
Mở trình duyệt tại **`http://localhost:8000/admin`** và đăng nhập bằng tài khoản Admin vừa tạo.

## 3. Các khu vực quản trị
- **Hàng chờ báo cáo**: xem báo cáo từ Android, ẩn bài (bắt buộc nhập lý do) hoặc đóng báo cáo không vi phạm.
- **Kiểm duyệt bài đăng**: ẩn bài kèm lý do công khai + ghi chú nội bộ, hoặc khôi phục về `VISIBLE` (tự động đồng bộ tìm kiếm & ghép cặp).
- **Đối soát ảnh cũ (ST37)**: kiểm tra URL ảnh legacy phát sinh từ xóa tài khoản và đánh dấu `REVIEWED` / `DELETED` / `IGNORED`.
