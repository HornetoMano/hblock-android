package br.felipe.hblock;

import android.app.Application;

import androidx.appcompat.app.AppCompatDelegate;

/**
 * Aplica o modo de tema salvo (Sistema/Claro/Escuro) <b>antes</b> de
 * qualquer Activity ser criada — é o ponto certo para o
 * {@link AppCompatDelegate}, que então cuida do tema Material 3
 * claro/escuro (e recria a tela ao trocar).
 */
public class HBlockApplication extends Application {

    @Override
    public void onCreate() {
        super.onCreate();
        AppCompatDelegate.setDefaultNightMode(
                BlocklistStore.nightModeFor(BlocklistStore.themeMode(this)));
    }
}
