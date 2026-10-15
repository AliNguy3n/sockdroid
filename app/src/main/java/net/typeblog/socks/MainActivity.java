package net.typeblog.socks;

import android.os.Bundle;
import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // On recreation (rotation, process restore) the framework has already restored
        // the fragment; replacing it would build and bind everything twice.
        if (savedInstanceState == null) {
            this.getSupportFragmentManager().beginTransaction().replace(android.R.id.content, new ProfileFragment()).commit();
        }
    }
}
