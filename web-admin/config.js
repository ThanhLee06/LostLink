// Cấu hình Firebase Web & API Base URL cho LostLink Web Admin (ADM-2)
// Khi mở trực tiếp qua FastAPI tại http://localhost:8000/admin thì API_BASE_URL tự dùng same-origin.
export const FIREBASE_CONFIG = {
  apiKey: "AIzaSyAg-T_xFDgRASYJLAxyCCEsoIq2FiY1_I4",
  authDomain: "lostlinkapp-9fd6e.firebaseapp.com",
  projectId: "lostlinkapp-9fd6e",
  storageBucket: "lostlinkapp-9fd6e.firebasestorage.app",
  messagingSenderId: "1078703584181",
  appId: "1:1078703584181:android:d81ba6c08352373fc09ffc",
};

export const API_BASE_URL = window.location.port === "8000"
  ? window.location.origin
  : "http://127.0.0.1:8000";
