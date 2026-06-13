package com.Taviak.capital.managers;

import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;

import com.Taviak.capital.database.AppDatabase;
import com.Taviak.capital.entities.User;
import com.Taviak.capital.models.Goal;
import com.Taviak.capital.models.Transaction;
import com.google.android.gms.tasks.Task;
import com.google.android.gms.tasks.Tasks;
import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.firestore.CollectionReference;
import com.google.firebase.firestore.DocumentReference;
import com.google.firebase.firestore.DocumentSnapshot;
import com.google.firebase.firestore.FieldValue;
import com.google.firebase.firestore.FirebaseFirestore;
import com.google.firebase.firestore.SetOptions;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

public class FirebaseBackupManager {
    private static final String TAG = "FirebaseBackupManager";

    // Коллекции в Firestore
    private static final String COLLECTION_BACKUPS = "backups";
    private static final String COLLECTION_USERS = "users";
    private static final String COLLECTION_TRANSACTIONS = "transactions";
    private static final String COLLECTION_GOALS = "goals";
    private static final String DOCUMENT_METADATA = "metadata";

    private Context context;
    private AppDatabase database;
    private FirebaseAuth auth;
    private FirebaseFirestore firestore;
    private Gson gson;
    private Handler mainHandler;

    private Executor executor;

    public FirebaseBackupManager(Context context) {
        this.context = context.getApplicationContext(); // Используем контекст приложения
        this.database = AppDatabase.getDatabase(this.context);
        this.auth = FirebaseAuth.getInstance();
        this.firestore = FirebaseFirestore.getInstance();
        this.mainHandler = new Handler(Looper.getMainLooper());

        // Настройка Gson с поддержкой дат
        this.gson = new GsonBuilder()
                .setDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
                .create();
        this.executor = Executors.newSingleThreadExecutor();
    }

    /**
     * Создание резервной копии всех данных в Firestore
     */
    public void createBackup() {
        FirebaseUser currentUser = auth.getCurrentUser();
        if (currentUser == null) {
            showToast("Для создания резервной копии необходимо войти в аккаунт");
            return;
        }

        showToast("Создание резервной копии...");

        // Используем созданный executor вместо AppDatabase.executor
        executor.execute(() -> {
            try {
                // Получаем экземпляр базы данных для этого потока
                AppDatabase db = AppDatabase.getDatabase(context);

                // Собираем все данные - КРИТИЧЕСКИЕ ИЗМЕНЕНИЯ:

                // 1. Получаем пользователя с обработкой null
                User user = db.userDao().getLoggedInUserSync();
                if (user == null) {
                    // Создаем временного пользователя, если нет в базе
                    user = new User();
                    user.setUserid(currentUser.getUid());
                    user.setEmail(currentUser.getEmail());
                    user.setName(currentUser.getDisplayName());
                    user.setCreatedAt(System.currentTimeMillis());
                    user.setLoggedin(true);

                    // Вставляем временного пользователя
                    db.userDao().insert(user);
                }

                Map<String, Object> backupData = convertUserToFlatMap(user);

                // 2. Получаем транзакции с безопасной обработкой
                List<Transaction> transactions = new ArrayList<>();
                try {
                    transactions = db.transactionDao().getAllTransactionsDirect();
                } catch (Exception e) {
                    Log.e(TAG, "Error getting transactions", e);
                }

                if (!transactions.isEmpty()) {
                    List<Map<String, Object>> transactionList = new ArrayList<>();
                    for (Transaction transaction : transactions) {
                        transactionList.add(convertTransactionToMap(transaction));
                    }
                    backupData.put("transactions", transactionList);
                } else {
                    backupData.put("transactions", new ArrayList<>());
                }

                // 3. Получаем цели с безопасной обработкой
                List<Goal> goals = new ArrayList<>();
                try {
                    goals = db.goalDao().getAllGoals();
                } catch (Exception e) {
                    Log.e(TAG, "Error getting goals", e);
                }

                if (!goals.isEmpty()) {
                    List<Map<String, Object>> goalList = new ArrayList<>();
                    for (Goal goal : goals) {
                        goalList.add(convertGoalToMap(goal));
                    }
                    backupData.put("goals", goalList);
                } else {
                    backupData.put("goals", new ArrayList<>());
                }

                // 4. Добавляем метаданные
                SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault());
                String formattedDate = sdf.format(new Date());

                backupData.put("backupDate", formattedDate);
                backupData.put("serverTimestamp", FieldValue.serverTimestamp());
                backupData.put("appVersion", getAppVersion());
                backupData.put("deviceInfo", getDeviceInfo());
                backupData.put("totalTransactions", transactions.size());
                backupData.put("totalGoals", goals.size());
                backupData.put("userId", currentUser.getUid());
                backupData.put("userEmail", currentUser.getEmail());
                backupData.put("timestamp", System.currentTimeMillis());

                // 5. Создаем уникальный ID для резервной копии
                String backupId = generateBackupId();

                // Сохраняем backupData в final переменную для использования в лямбде
                final Map<String, Object> finalBackupData = backupData;

                // 6. Сохраняем в Firestore в главном потоке
                mainHandler.post(() -> {
                    DocumentReference backupRef = firestore.collection(COLLECTION_BACKUPS)
                            .document(currentUser.getUid())
                            .collection("userBackups")
                            .document(backupId);

                    // Используем merge() для частичного обновления
                    backupRef.set(finalBackupData, SetOptions.merge())
                            .addOnSuccessListener(aVoid -> {
                                // Сохраняем информацию о метаданных
                                saveBackupMetadata(currentUser.getUid(), backupId);
                                showToast("✅ Резервная копия создана успешно");
                                Log.i(TAG, "Резервная копия сохранена: " + backupId);

                                // Логируем содержимое для отладки
                                logBackupContents(finalBackupData);
                            })
                            .addOnFailureListener(e -> {
                                Log.e(TAG, "Ошибка сохранения резервной копии", e);
                                showToast("❌ Ошибка: " + getFirestoreErrorMessage(e));
                            });
                });

            } catch (Exception e) {
                Log.e(TAG, "Ошибка создания резервной копии", e);
                showToast("❌ Ошибка создания резервной копии: " + e.getMessage());
            }
        });
    }
    private void logBackupContents(Map<String, Object> backupData) {
        try {
            Log.d(TAG, "=== BACKUP CONTENTS ===");
            Log.d(TAG, "User exists: " + backupData.containsKey("user_id"));
            Log.d(TAG, "Transactions count: " +
                    (backupData.containsKey("transactions") ?
                            ((List<?>)backupData.get("transactions")).size() : 0));
            Log.d(TAG, "Goals count: " +
                    (backupData.containsKey("goals") ?
                            ((List<?>)backupData.get("goals")).size() : 0));

            // Логируем некоторые поля пользователя для проверки
            if (backupData.containsKey("user_id")) {
                Log.d(TAG, "User ID: " + backupData.get("user_id"));
                Log.d(TAG, "User email: " + backupData.get("user_email"));
            }

            Log.d(TAG, "Backup timestamp: " + backupData.get("timestamp"));
            Log.d(TAG, "=== END BACKUP CONTENTS ===");
        } catch (Exception e) {
            Log.e(TAG, "Error logging backup contents", e);
        }
    }
    /**
     * Восстановление из конкретной резервной копии
     */
    public void restoreFromBackup(String backupId) {
        FirebaseUser currentUser = auth.getCurrentUser();
        if (currentUser == null) {
            showToast("Для восстановления необходимо войти в аккаунт");
            return;
        }

        showToast("Восстановление данных...");

        firestore.collection(COLLECTION_BACKUPS)
                .document(currentUser.getUid())
                .collection("userBackups")
                .document(backupId)
                .get()
                .addOnSuccessListener(documentSnapshot -> {
                    if (documentSnapshot.exists()) {
                        restoreDataFromSnapshot(documentSnapshot);
                    } else {
                        showToast("Резервная копия не найдена");
                    }
                })
                .addOnFailureListener(e -> {
                    Log.e(TAG, "Ошибка загрузки резервной копии", e);
                    showToast("Ошибка загрузки: " + getFirestoreErrorMessage(e));
                });
    }

    /**
     * Восстановление данных из снимка
     */
    private void restoreDataFromSnapshot(DocumentSnapshot snapshot) {
        // Используем СВОЙ executor вместо AppDatabase.executor
        executor.execute(() -> {
            try {
                // Получаем экземпляр базы данных для этого потока
                AppDatabase db = AppDatabase.getDatabase(context);

                Map<String, Object> data = snapshot.getData();
                if (data == null) {
                    mainHandler.post(() -> showToast("Данные резервной копии пусты"));
                    return;
                }

                // Логируем содержимое для отладки
                logRestoreContents(data);

                // Выполняем всю операцию в одной транзакции Room
                db.runInTransaction(() -> {
                    try {
                        // 1. Очищаем текущие данные
                        db.transactionDao().deleteAllTransactions();
                        db.goalDao().deleteAllGoals();

                        Log.d(TAG, "Current data cleared");

                        // 2. Восстанавливаем пользователя
                        User user = restoreUserFromFlatMap(data);
                        if (user != null) {
                            // Получаем и удаляем существующего пользователя
                            User existingUser = db.userDao().getLoggedInUserSync();
                            if (existingUser != null) {
                                db.userDao().deleteUser(existingUser);
                                Log.d(TAG, "Existing user deleted: " + existingUser.getEmail());
                            }

                            db.userDao().insert(user);
                            Log.d(TAG, "User restored: " + user.getEmail());
                        } else {
                            Log.w(TAG, "User data is null in backup");
                        }

                        // 3. Восстанавливаем транзакции
                        int restoredTransactions = 0;
                        if (data.containsKey("transactions")) {
                            Object transactionsObj = data.get("transactions");
                            if (transactionsObj instanceof List) {
                                List<?> transactionsList = (List<?>) transactionsObj;
                                Log.d(TAG, "Found " + transactionsList.size() + " transactions to restore");

                                for (Object item : transactionsList) {
                                    if (item instanceof Map) {
                                        try {
                                            @SuppressWarnings("unchecked")
                                            Map<String, Object> transactionMap = (Map<String, Object>) item;
                                            Transaction transaction = convertMapToTransaction(transactionMap);
                                            if (transaction != null) {
                                                // Устанавливаем актуальный user_id
                                                if (user != null) {
                                                    // Проверяем, есть ли поле для user_id в Transaction
                                                    // Если нет, возможно нужно добавить его в модель
                                                }
                                                db.transactionDao().insert(transaction);
                                                restoredTransactions++;
                                            }
                                        } catch (Exception e) {
                                            Log.e(TAG, "Error restoring transaction", e);
                                        }
                                    }
                                }
                            }
                        }
                        Log.d(TAG, "Restored " + restoredTransactions + " transactions");

                        // 4. Восстанавливаем цели
                        int restoredGoals = 0;
                        if (data.containsKey("goals")) {
                            Object goalsObj = data.get("goals");
                            if (goalsObj instanceof List) {
                                List<?> goalsList = (List<?>) goalsObj;
                                Log.d(TAG, "Found " + goalsList.size() + " goals to restore");

                                for (Object item : goalsList) {
                                    if (item instanceof Map) {
                                        try {
                                            @SuppressWarnings("unchecked")
                                            Map<String, Object> goalMap = (Map<String, Object>) item;
                                            Goal goal = convertMapToGoal(goalMap);
                                            if (goal != null) {
                                                db.goalDao().insert(goal);
                                                restoredGoals++;
                                            }
                                        } catch (Exception e) {
                                            Log.e(TAG, "Error restoring goal", e);
                                        }
                                    }
                                }
                            }
                        }
                        Log.d(TAG, "Restored " + restoredGoals + " goals");

                        // Возвращаем результат для отладки
                        Map<String, Integer> result = new HashMap<>();
                        result.put("transactions", restoredTransactions);
                        result.put("goals", restoredGoals);
                        return result;

                    } catch (Exception e) {
                        Log.e(TAG, "Error in database transaction", e);
                        // Откатываем транзакцию при ошибке
                        throw new RuntimeException("Database transaction failed", e);
                    }
                });

                // Показываем сообщение об успехе в главном потоке
                mainHandler.post(() -> {
                    showToast("✅ Данные восстановлены успешно");
                    // Можно обновить UI или уведомить другие компоненты
                    notifyDataRestored();
                });

                Log.i(TAG, "Данные восстановлены из резервной копии");

            } catch (Exception e) {
                Log.e(TAG, "Ошибка восстановления данных", e);
                mainHandler.post(() -> {
                    showToast("❌ Ошибка восстановления: " + e.getMessage());
                });
            }
        });
    }

// Добавьте эти вспомогательные методы в класс:

    /**
     * Логирует содержимое данных для восстановления
     */
    private void logRestoreContents(Map<String, Object> data) {
        try {
            Log.d(TAG, "=== RESTORE DATA CONTENTS ===");
            Log.d(TAG, "Keys in data: " + data.keySet());

            // Проверяем пользователя
            if (data.containsKey("user_id")) {
                Log.d(TAG, "User ID: " + data.get("user_id"));
                Log.d(TAG, "User email: " + data.get("user_email"));
            }

            // Проверяем транзакции
            if (data.containsKey("transactions")) {
                Object transactions = data.get("transactions");
                if (transactions instanceof List) {
                    Log.d(TAG, "Transactions count: " + ((List<?>) transactions).size());
                }
            } else {
                Log.d(TAG, "No transactions key found");
            }

            // Проверяем цели
            if (data.containsKey("goals")) {
                Object goals = data.get("goals");
                if (goals instanceof List) {
                    Log.d(TAG, "Goals count: " + ((List<?>) goals).size());
                }
            } else {
                Log.d(TAG, "No goals key found");
            }

            Log.d(TAG, "Backup timestamp: " + data.get("timestamp"));
            Log.d(TAG, "=== END RESTORE DATA ===");
        } catch (Exception e) {
            Log.e(TAG, "Error logging restore contents", e);
        }
    }

    /**
     * Уведомляет о завершении восстановления
     */
    private void notifyDataRestored() {
        try {
            // Можно отправить широковещательное сообщение или обновить LiveData
            Intent intent = new Intent("DATA_RESTORED_ACTION");
            intent.putExtra("timestamp", System.currentTimeMillis());
            context.sendBroadcast(intent);

            Log.d(TAG, "Data restore notification sent");
        } catch (Exception e) {
            Log.e(TAG, "Error notifying data restored", e);
        }
    }

    /**
     * Экспорт всех данных в отдельные коллекции (для аналитики)
     */
    public void exportToSeparateCollections() {
        FirebaseUser currentUser = auth.getCurrentUser();
        if (currentUser == null) {
            showToast("Для экспорта необходимо войти в аккаунт");
            return;
        }

        showToast("Экспорт данных...");

        executor.execute(() -> {
            try {
                AppDatabase db = AppDatabase.getDatabase(context);
                List<Task<?>> tasks = new ArrayList<>();

                // 1. Экспорт пользователя
                User user = db.userDao().getLoggedInUserSync();
                if (user == null) {
                    // Создаем базового пользователя если нет
                    user = new User();
                    user.setUserid(currentUser.getUid());
                    user.setEmail(currentUser.getEmail());
                    db.userDao().insert(user);
                }

                Map<String, Object> userMap = convertUserToFlatMap(user);
                userMap.put("lastSync", FieldValue.serverTimestamp());
                userMap.put("syncTimestamp", System.currentTimeMillis());

                DocumentReference userRef = firestore.collection(COLLECTION_USERS)
                        .document(currentUser.getUid());

                tasks.add(userRef.set(userMap, SetOptions.merge()));

                // 2. Экспорт транзакций (более безопасный подход)
                try {
                    List<Transaction> transactions = db.transactionDao().getAllTransactionsDirect();
                    if (!transactions.isEmpty()) {
                        CollectionReference transactionsRef = firestore.collection(COLLECTION_USERS)
                                .document(currentUser.getUid())
                                .collection(COLLECTION_TRANSACTIONS);

                        // Добавляем все транзакции
                        for (Transaction transaction : transactions) {
                            Map<String, Object> transactionMap = convertTransactionToMap(transaction);
                            transactionMap.put("userId", currentUser.getUid());
                            transactionMap.put("syncDate", FieldValue.serverTimestamp());
                            transactionMap.put("localId", transaction.getId()); // Сохраняем локальный ID
                            tasks.add(transactionsRef.add(transactionMap));
                        }
                        Log.d(TAG, "Exporting " + transactions.size() + " transactions");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Error exporting transactions", e);
                }

                // 3. Экспорт целей
                try {
                    List<Goal> goals = db.goalDao().getAllGoals();
                    if (!goals.isEmpty()) {
                        CollectionReference goalsRef = firestore.collection(COLLECTION_USERS)
                                .document(currentUser.getUid())
                                .collection(COLLECTION_GOALS);

                        for (Goal goal : goals) {
                            Map<String, Object> goalMap = convertGoalToMap(goal);
                            goalMap.put("userId", currentUser.getUid());
                            goalMap.put("syncDate", FieldValue.serverTimestamp());
                            goalMap.put("localId", goal.getId());
                            tasks.add(goalsRef.add(goalMap));
                        }
                        Log.d(TAG, "Exporting " + goals.size() + " goals");
                    }
                } catch (Exception e) {
                    Log.e(TAG, "Error exporting goals", e);
                }

                // 4. Ждем завершения всех задач
                if (!tasks.isEmpty()) {
                    mainHandler.post(() -> {
                        Tasks.whenAllComplete(tasks).addOnCompleteListener(task -> {
                            if (task.isSuccessful()) {
                                showToast("✅ Данные экспортированы в Firestore");
                                Log.i(TAG, "Экспорт завершен успешно, задач: " + tasks.size());
                            } else {
                                Exception exception = task.getException();
                                Log.e(TAG, "Ошибка экспорта", exception);
                                showToast("❌ Ошибка экспорта: " + getFirestoreErrorMessage(exception));
                            }
                        });
                    });
                } else {
                    showToast("Нет данных для экспорта");
                }

            } catch (Exception e) {
                Log.e(TAG, "Ошибка экспорта", e);
                showToast("❌ Ошибка экспорта: " + e.getMessage());
            }
        });
    }

    /**
     * Получение списка всех резервных копий
     */
    /**
     * Получение списка всех резервных копий
     */
    public void listBackups(BackupListCallback callback) {
        FirebaseUser currentUser = auth.getCurrentUser();
        if (currentUser == null) {
            callback.onError("Пользователь не авторизован");
            return;
        }

        firestore.collection(COLLECTION_BACKUPS)
                .document(currentUser.getUid())
                .collection("userBackups")
                .orderBy("timestamp", com.google.firebase.firestore.Query.Direction.DESCENDING)
                .get()
                .addOnSuccessListener(querySnapshot -> {
                    List<BackupInfo> backups = new ArrayList<>();
                    for (DocumentSnapshot doc : querySnapshot.getDocuments()) {
                        BackupInfo info = new BackupInfo();
                        info.id = doc.getId();

                        // ИСПРАВЛЕННАЯ ЧАСТЬ: правильно получаем дату
                        info.date = getBackupDateFromDocument(doc);

                        // Получаем количество транзакций
                        Object transactionsObj = doc.get("totalTransactions");
                        if (transactionsObj instanceof Long) {
                            info.transactionCount = ((Long) transactionsObj).intValue();
                        } else if (transactionsObj instanceof Integer) {
                            info.transactionCount = (Integer) transactionsObj;
                        } else {
                            info.transactionCount = 0;
                        }

                        // Получаем количество целей
                        Object goalsObj = doc.get("totalGoals");
                        if (goalsObj instanceof Long) {
                            info.goalCount = ((Long) goalsObj).intValue();
                        } else if (goalsObj instanceof Integer) {
                            info.goalCount = (Integer) goalsObj;
                        } else {
                            info.goalCount = 0;
                        }

                        info.deviceInfo = doc.getString("deviceInfo");

                        // Дополнительная информация для отладки
                        info.userEmail = doc.getString("userEmail");
                        info.backupDateString = doc.getString("backupDate");

                        backups.add(info);
                    }
                    callback.onSuccess(backups);
                })
                .addOnFailureListener(e -> {
                    Log.e(TAG, "Ошибка получения списка резервных копий", e);
                    callback.onError("Ошибка загрузки: " + e.getMessage());
                });
    }

    /**
     * Безопасное получение даты из документа
     */
    private Date getBackupDateFromDocument(DocumentSnapshot doc) {
        try {
            // 1. Попробуем получить как Timestamp (если использовали FieldValue.serverTimestamp())
            com.google.firebase.Timestamp timestamp = doc.getTimestamp("serverTimestamp");
            if (timestamp != null) {
                return timestamp.toDate();
            }

            // 2. Попробуем получить как Timestamp из поля backupDate
            timestamp = doc.getTimestamp("backupDate");
            if (timestamp != null) {
                return timestamp.toDate();
            }

            // 3. Попробуем получить как Date
            Date date = doc.getDate("backupDate");
            if (date != null) {
                return date;
            }

            // 4. Попробуем получить timestamp как число
            Long timestampLong = doc.getLong("timestamp");
            if (timestampLong != null) {
                return new Date(timestampLong);
            }

            // 5. Попробуем получить строку и распарсить её
            String dateString = doc.getString("backupDate");
            if (dateString != null && !dateString.isEmpty()) {
                try {
                    SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.getDefault());
                    return sdf.parse(dateString);
                } catch (ParseException e) {
                    Log.w(TAG, "Failed to parse date string: " + dateString, e);
                }
            }

            // 6. Используем текущую дату как запасной вариант
            return new Date();

        } catch (Exception e) {
            Log.e(TAG, "Error getting backup date from document", e);
            return new Date();
        }
    }

    /**
     * Удаление резервной копии
     */
    public void deleteBackup(String backupId) {
        FirebaseUser currentUser = auth.getCurrentUser();
        if (currentUser == null) return;

        firestore.collection(COLLECTION_BACKUPS)
                .document(currentUser.getUid())
                .collection("userBackups")
                .document(backupId)
                .delete()
                .addOnSuccessListener(aVoid -> {
                    showToast("Резервная копия удалена");
                    Log.i(TAG, "Резервная копия удалена: " + backupId);
                })
                .addOnFailureListener(e -> {
                    Log.e(TAG, "Ошибка удаления резервной копии", e);
                    showToast("Ошибка удаления: " + e.getMessage());
                });
    }

    // ===== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ =====

    /**
     * Конвертирует пользователя в плоский Map (без вложенных объектов)
     */
    private Map<String, Object> convertUserToFlatMap(User user) {
        Map<String, Object> map = new HashMap<>();
        if (user == null) {
            Log.w(TAG, "User is null in convertUserToFlatMap");
            return map;
        }

        try {
            // Базовые поля
            map.put("user_id", user.getUserid() != null ? user.getUserid() : "");
            map.put("user_email", user.getEmail() != null ? user.getEmail() : "");
            map.put("user_name", user.getName() != null ? user.getName() : "");
            map.put("user_createdAt", user.getCreatedAt() != 0 ? user.getCreatedAt() : System.currentTimeMillis());
            map.put("user_isLoggedIn", user.isLoggedin());

            // Обработка изображения профиля
            byte[] profileImage = user.getProfileImage();
            if (profileImage != null && profileImage.length > 0) {
                if (profileImage.length > 500000) { // 500KB лимит
                    Log.w(TAG, "Profile image too large: " + profileImage.length + " bytes, skipping");
                    map.put("user_profileImage", null);
                    map.put("user_profileImage_note", "Image skipped - too large");
                } else {
                    try {
                        String base64Image = Base64.encodeToString(profileImage, Base64.NO_WRAP);
                        map.put("user_profileImage", base64Image);
                        Log.d(TAG, "Profile image encoded: " + base64Image.length() + " chars");
                    } catch (Exception e) {
                        Log.e(TAG, "Error encoding profile image", e);
                        map.put("user_profileImage", null);
                    }
                }
            } else {
                map.put("user_profileImage", null);
                Log.d(TAG, "No profile image to save");
            }

            Log.d(TAG, "User converted to map: " + user.getEmail());
        } catch (Exception e) {
            Log.e(TAG, "Error converting user to flat map", e);
        }

        return map;
    }

    /**
     * Восстанавливает пользователя из плоского Map
     */
    private User restoreUserFromFlatMap(Map<String, Object> data) {
        try {
            if (data == null) return null;

            User user = new User();
            user.setUserid(getStringSafe(data, "user_id"));
            user.setEmail(getStringSafe(data, "user_email"));
            user.setName(getStringSafe(data, "user_name"));

            Object createdAt = data.get("user_createdAt");
            if (createdAt instanceof Long) {
                user.setCreatedAt((Long) createdAt);
            }

            Object isLoggedIn = data.get("user_isLoggedIn");
            if (isLoggedIn instanceof Boolean) {
                user.setLoggedin((Boolean) isLoggedIn);
            }

            // Восстанавливаем изображение если есть
            Object profileImage = data.get("user_profileImage");
            if (profileImage instanceof String) {
                String base64Image = (String) profileImage;
                if (base64Image != null && !base64Image.isEmpty() &&
                        !base64Image.equals("null")) {
                    try {
                        byte[] imageBytes = Base64.decode(base64Image, Base64.DEFAULT);
                        user.setProfileImage(imageBytes);
                    } catch (IllegalArgumentException e) {
                        Log.e(TAG, "Error decoding profile image", e);
                    }
                }
            }

            return user;
        } catch (Exception e) {
            Log.e(TAG, "Error restoring user from flat map", e);
            return null;
        }
    }

    // ===== МЕТОДЫ КОНВЕРТАЦИИ =====

    private Map<String, Object> convertTransactionToMap(Transaction transaction) {
        Map<String, Object> map = new HashMap<>();
        try {
            map.put("id", transaction.getId());
            map.put("amount", transaction.getAmount());
            map.put("category", transaction.getCategory());
            map.put("description", transaction.getDescription());
            map.put("date", transaction.getDate() != null ? transaction.getDate().getTime() : null);
            map.put("type", transaction.getType());
            map.put("isIncome", transaction.isIncome());
        } catch (Exception e) {
            Log.e(TAG, "Error converting transaction to map", e);
        }
        return map;
    }

    private Transaction convertMapToTransaction(Map<String, Object> map) {
        try {
            if (map == null) return null;

            double amount = getDoubleSafe(map, "amount", 0.0);
            String category = getStringSafe(map, "category");
            String description = getStringSafe(map, "description");
            String type = getStringSafe(map, "type");
            boolean isIncome = getBooleanSafe(map, "isIncome", false);

            Transaction transaction = new Transaction(amount, category, description, null, type, isIncome);

            // Восстанавливаем дату
            Object dateObj = map.get("date");
            if (dateObj instanceof Long) {
                transaction.setDate(new Date((Long) dateObj));
            } else if (dateObj instanceof Date) {
                transaction.setDate((Date) dateObj);
            }

            Object idObj = map.get("id");
            if (idObj instanceof Number) {
                transaction.setId(((Number) idObj).intValue());
            }

            return transaction;
        } catch (Exception e) {
            Log.e(TAG, "Error converting map to transaction", e);
            return null;
        }
    }

    private Map<String, Object> convertGoalToMap(Goal goal) {
        Map<String, Object> map = new HashMap<>();
        try {
            map.put("id", goal.getId());
            map.put("title", goal.getTitle());
            map.put("description", goal.getDescription());
            map.put("targetAmount", goal.getTargetAmount());
            map.put("currentAmount", goal.getCurrentAmount());
            map.put("deadline", goal.getDeadline() != null ? goal.getDeadline().getTime() : null);
            map.put("createdAt", goal.getCreatedAt() != null ? goal.getCreatedAt().getTime() : null);
            map.put("completed", goal.isCompleted());
            map.put("category", goal.getCategory());
            map.put("priority", goal.getPriority());
            map.put("status", goal.getStatus());
            map.put("completedAt", goal.getCompletedAt() != null ? goal.getCompletedAt().getTime() : null);
        } catch (Exception e) {
            Log.e(TAG, "Error converting goal to map", e);
        }
        return map;
    }

    private Goal convertMapToGoal(Map<String, Object> map) {
        try {
            if (map == null) return null;

            Goal goal = new Goal();

            Object idObj = map.get("id");
            if (idObj instanceof Number) {
                goal.setId(((Number) idObj).intValue());
            }

            goal.setTitle(getStringSafe(map, "title"));
            goal.setDescription(getStringSafe(map, "description"));

            goal.setTargetAmount(getDoubleSafe(map, "targetAmount", 0.0));
            goal.setCurrentAmount(getDoubleSafe(map, "currentAmount", 0.0));

            // Восстанавливаем даты
            restoreDateFromMap(map, "deadline", goal::setDeadline);
            restoreDateFromMap(map, "createdAt", goal::setCreatedAt);
            restoreDateFromMap(map, "completedAt", goal::setCompletedAt);

            goal.setCompleted(getBooleanSafe(map, "completed", false));
            goal.setCategory(getStringSafe(map, "category"));
            goal.setPriority(getIntSafe(map, "priority", 0));
            goal.setStatus(getIntSafe(map, "status", 0));

            return goal;
        } catch (Exception e) {
            Log.e(TAG, "Error converting map to goal", e);
            return null;
        }
    }

    // ===== ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ ДЛЯ БЕЗОПАСНОГО ДОСТУПА К ДАННЫМ =====

    private String getStringSafe(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value instanceof String ? (String) value : "";
    }

    private double getDoubleSafe(Map<String, Object> map, String key, double defaultValue) {
        try {
            Object value = map.get(key);
            if (value instanceof Number) {
                return ((Number) value).doubleValue();
            } else if (value instanceof String) {
                return Double.parseDouble((String) value);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting double for key: " + key, e);
        }
        return defaultValue;
    }

    private int getIntSafe(Map<String, Object> map, String key, int defaultValue) {
        try {
            Object value = map.get(key);
            if (value instanceof Number) {
                return ((Number) value).intValue();
            } else if (value instanceof String) {
                return Integer.parseInt((String) value);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting int for key: " + key, e);
        }
        return defaultValue;
    }

    private boolean getBooleanSafe(Map<String, Object> map, String key, boolean defaultValue) {
        try {
            Object value = map.get(key);
            if (value instanceof Boolean) {
                return (Boolean) value;
            } else if (value instanceof String) {
                return Boolean.parseBoolean((String) value);
            } else if (value instanceof Number) {
                return ((Number) value).intValue() != 0;
            }
        } catch (Exception e) {
            Log.e(TAG, "Error getting boolean for key: " + key, e);
        }
        return defaultValue;
    }

    private void restoreDateFromMap(Map<String, Object> map, String key, java.util.function.Consumer<Date> setter) {
        try {
            Object value = map.get(key);
            if (value instanceof Long) {
                setter.accept(new Date((Long) value));
            } else if (value instanceof Date) {
                setter.accept((Date) value);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error restoring date for key: " + key, e);
        }
    }

    // ===== ОСНОВНЫЕ ВСПОМОГАТЕЛЬНЫЕ МЕТОДЫ =====

    private String generateBackupId() {
        SimpleDateFormat sdf = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault());
        return "backup_" + sdf.format(new Date());
    }

    private void saveBackupMetadata(String userId, String backupId) {
        try {
            // Сохраняем информацию о последней резервной копии в локальное хранилище
            context.getSharedPreferences("backup_prefs", Context.MODE_PRIVATE)
                    .edit()
                    .putString("last_backup_id", backupId)
                    .putLong("last_backup_time", System.currentTimeMillis())
                    .apply();

            // Также сохраняем метаданные в отдельный документ
            Map<String, Object> metadata = new HashMap<>();
            metadata.put("lastBackupId", backupId);
            metadata.put("lastBackupTimestamp", System.currentTimeMillis());
            metadata.put("lastBackupDate", FieldValue.serverTimestamp());

            firestore.collection(COLLECTION_BACKUPS)
                    .document(userId)
                    .collection(DOCUMENT_METADATA)
                    .document("latest")
                    .set(metadata, SetOptions.merge())
                    .addOnFailureListener(e -> {
                        Log.w(TAG, "Failed to save metadata", e);
                    });
        } catch (Exception e) {
            Log.e(TAG, "Error saving backup metadata", e);
        }
    }

    private void cleanupLargeDataBeforeExport(AppDatabase db) {
        try {
            User user = db.userDao().getLoggedInUserSync();
            if (user != null && user.getProfileImage() != null) {
                if (user.getProfileImage().length > 500000) { // 500KB
                    Log.w(TAG, "Clearing large profile image (" +
                            user.getProfileImage().length + " bytes) before export");
                    user.setProfileImage(null);
                    db.userDao().update(user);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error cleaning up large data", e);
        }
    }

    private String getFirestoreErrorMessage(Exception e) {
        if (e == null) return "Неизвестная ошибка";

        String message = e.getMessage();
        if (message == null) return "Ошибка без сообщения";

        if (message.contains("invalid nested entity")) {
            return "Некорректная структура данных. Пожалуйста, обновите приложение.";
        } else if (message.contains("profileImage") && message.contains("longer than")) {
            return "Изображение профиля слишком большое. Уменьшите размер изображения.";
        } else if (message.contains("PERMISSION_DENIED")) {
            return "Нет доступа к облаку. Проверьте авторизацию.";
        } else if (message.contains("UNAVAILABLE") || message.contains("network")) {
            return "Нет интернет-соединения.";
        } else if (message.contains("deadline") || message.contains("timeout")) {
            return "Таймаут соединения. Проверьте интернет.";
        }

        return message.length() > 100 ? message.substring(0, 100) + "..." : message;
    }

    private void showRestoreConfirmationDialog(String userId) {
        // Проверяем, есть ли резервные копии
        firestore.collection(COLLECTION_BACKUPS)
                .document(userId)
                .collection("userBackups")
                .orderBy("timestamp", com.google.firebase.firestore.Query.Direction.DESCENDING)
                .limit(1)
                .get()
                .addOnSuccessListener(querySnapshot -> {
                    if (!querySnapshot.isEmpty()) {
                        DocumentSnapshot latestBackup = querySnapshot.getDocuments().get(0);
                        Date backupDate = latestBackup.getDate("backupDate");
                        if (backupDate == null) {
                            Long timestamp = latestBackup.getLong("timestamp");
                            if (timestamp != null) {
                                backupDate = new Date(timestamp);
                            }
                        }

                        int transactionCount = latestBackup.getLong("totalTransactions") != null ?
                                latestBackup.getLong("totalTransactions").intValue() : 0;
                        int goalCount = latestBackup.getLong("totalGoals") != null ?
                                latestBackup.getLong("totalGoals").intValue() : 0;

                        String message = String.format(Locale.getDefault(),
                                "Восстановить данные из резервной копии от %s?\n\n" +
                                        "Содержимое:\n" +
                                        "• Транзакций: %d\n" +
                                        "• Целей: %d\n\n" +
                                        "ВНИМАНИЕ: Все текущие данные будут заменены!",
                                backupDate != null ?
                                        new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(backupDate) :
                                        "неизвестная дата",
                                transactionCount, goalCount);

                        showAlertDialog("Восстановление данных", message,
                                () -> restoreFromBackup(latestBackup.getId()));
                    } else {
                        showToast("Резервные копии не найдены");
                    }
                })
                .addOnFailureListener(e -> {
                    Log.e(TAG, "Ошибка проверки резервных копий", e);
                    showToast("Ошибка: " + e.getMessage());
                });
    }

    private void showAlertDialog(String title, String message, Runnable positiveAction) {
        mainHandler.post(() -> {
            try {
                androidx.appcompat.app.AlertDialog.Builder builder = new androidx.appcompat.app.AlertDialog.Builder(context);
                builder.setTitle(title)
                        .setMessage(message)
                        .setPositiveButton("Восстановить", (dialog, which) -> positiveAction.run())
                        .setNegativeButton("Отмена", null)
                        .show();
            } catch (Exception e) {
                Log.e(TAG, "Error showing alert dialog", e);
            }
        });
    }

    private void showToast(String message) {
        mainHandler.post(() -> {
            try {
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                Log.e(TAG, "Error showing toast", e);
            }
        });
    }

    private String getAppVersion() {
        try {
            return context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0)
                    .versionName;
        } catch (Exception e) {
            return "1.0.0";
        }
    }

    private String getDeviceInfo() {
        return android.os.Build.MODEL + " (" + android.os.Build.VERSION.RELEASE + ")";
    }

    // ===== ИНТЕРФЕЙСЫ И КЛАССЫ ДАННЫХ =====

    public interface BackupListCallback {
        void onSuccess(List<BackupInfo> backups);
        void onError(String error);
    }

    public static class BackupInfo {
        public String id;
        public Date date;
        public int transactionCount;
        public int goalCount;
        public String deviceInfo;
        public String userEmail; // для отладки
        public String backupDateString; // для отладки

        public String getFormattedDate() {
            if (date == null) {
                if (backupDateString != null && !backupDateString.isEmpty()) {
                    return backupDateString;
                }
                return "Дата неизвестна";
            }
            return new SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(date);
        }

        // Метод для получения подробной информации (для логов)
        public String getDebugInfo() {
            return String.format(Locale.getDefault(),
                    "ID: %s, Date: %s, Transactions: %d, Goals: %d, Device: %s",
                    id, getFormattedDate(), transactionCount, goalCount, deviceInfo);
        }
    }
}