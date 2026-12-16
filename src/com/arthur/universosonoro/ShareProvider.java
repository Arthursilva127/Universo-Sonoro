package com.arthur.universosonoro;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/**
 * Universo Sonoro v8 — provedor de arquivos para compartilhar músicas.
 * Serve (só leitura) os arquivos de áudio que o usuário escolheu
 * compartilhar, direto da pasta de cache do app (cache/shared/).
 * Não usa androidx (o build é javac/d8 puro), por isso é um
 * ContentProvider próprio e mínimo: só openFile/getType funcionam.
 * O nome do arquivo vem sanitizado do ShareBridge e o caminho é
 * verificado contra a pasta — nada fora de cache/shared é servido.
 */
public class ShareProvider extends ContentProvider {

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public String getType(Uri uri) {
        String name = uri.getLastPathSegment();
        if (name == null) return "audio/mpeg";
        String lower = name.toLowerCase();
        if (lower.endsWith(".wav")) return "audio/wav";
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".ogg") || lower.endsWith(".opus")) return "audio/ogg";
        if (lower.endsWith(".m4a") || lower.endsWith(".mp4")) return "audio/mp4";
        return "audio/mpeg";
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode)
            throws FileNotFoundException {
        String name = uri.getLastPathSegment();
        if (name == null || name.contains("/") || name.contains("\\")
                || name.contains("..")) {
            throw new FileNotFoundException("nome de arquivo inválido");
        }
        File dir = new File(getContext().getCacheDir(), "shared");
        File f = new File(dir, name);
        try {
            String canonicalDir = dir.getCanonicalPath();
            String canonicalFile = f.getCanonicalPath();
            if (!canonicalFile.startsWith(canonicalDir + File.separator)) {
                throw new FileNotFoundException("fora da pasta de compartilhamento");
            }
        } catch (java.io.IOException e) {
            throw new FileNotFoundException("caminho inválido");
        }
        if (!f.exists()) throw new FileNotFoundException("arquivo não encontrado");
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection,
                      String[] selectionArgs) {
        return 0;
    }
}
